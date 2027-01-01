package dev.spectralgi;

import dev.spectralgi.api.Environment;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Everything the offline renderer needs to trace a captured moment without the game: the packed section
 * quads (exactly as uploaded, shared-face media included), the block atlas and PBR atlases, the camera
 * block (relative to the floating origin) and the exposure at capture time. Stored gzip-compressed.
 */
public final class SceneSnapshot {
    // "SGSN"; 2 adds the camera medium; 3 adds the HDRI (normalised, as the real-time renderer used it) and the block
    // atlas height per unit v (entity textures are appended below the block atlas; its own UVs stay valid)
    // 4 appends environment and extension data after the original sections. The first 32 floats stay fixed.
    // 5 records live distance tiers. 6 appends presentation controls. Old and
    // synthetic scenes keep the smallest format which represents their settings.
    private static final int MAGIC = 0x4E534753, VERSION = 6;
    static final int BASE_CAMERA = 32, MAX_CAMERA = Environment.MAX_CAMERA;
    /** Live sampling distances in blocks. Offline photography always uses its own full scene. */
    public record LiveTiers(float distance, int farBounces, float coverageBand, float lightRange) {
        /** Values historically used by headless replay of scene versions 1 through 4. */
        public static final LiveTiers DEFAULT = new LiveTiers(0, 3, 0, 48);

        public LiveTiers {
            if (!(distance >= 0 && distance <= 65536) || farBounces < 1 || farBounces > 12
                    || !(coverageBand >= 0 && coverageBand <= 65536) || !(lightRange >= 48 && lightRange <= 1024))
                throw new IllegalArgumentException("Invalid live distance or bounce count");
        }

        void apply() { NativeBridge.tiers(distance, farBounces, coverageBand, lightRange); }

        private void write(DataOutputStream out) throws IOException {
            out.writeFloat(distance);
            out.writeInt(farBounces);
            out.writeFloat(coverageBand);
            out.writeFloat(lightRange);
        }

        private static LiveTiers read(DataInputStream in) throws IOException {
            try {
                return new LiveTiers(in.readFloat(), in.readInt(), in.readFloat(), in.readFloat());
            } catch (IllegalArgumentException bad) {
                throw new IOException("Invalid live tiers in scene", bad);
            }
        }
    }
    public LiveTiers liveTiers = LiveTiers.DEFAULT;
    /** Null for scenes without an observed game display. */
    public LiveDisplay liveDisplay;

    private String fingerprint;
    /** SHA-256 of the record as loaded. Does not track subsequent edits. Null for an unsaved capture. */
    public String fingerprint() { return fingerprint; }
    /** The source record plus camera edits made after loading, including an in-memory graphics pack. */
    String filmKey() {
        if (fingerprint == null) throw new IllegalStateException("A resumable film needs a saved source scene");
        ByteBuffer buffer = ByteBuffer.allocate(4 + camera.length * 4);
        buffer.putInt(cameraMedium);
        for (float value : camera) buffer.putInt(Float.floatToRawIntBits(value));
        return fingerprint + "/" + HexFormat.of().formatHex(digest().digest(buffer.array()));
    }

    public record Section(int x, int y, int z, int count, ByteBuffer quads) {}
    /** Section keys of entity quads: the terrain key's y + ENTITY_KEY_Y (native keyY() maps it back). */
    public static final int ENTITY_KEY_Y = 8192;
    /** A skyward column key. Its proxy vertices already carry absolute y. */
    public static final int HORIZON_KEY_Y = -8192;
    /** Reduced terrain in groups of four by four chunks, also in absolute y. */
    public static final int LANDSCAPE_KEY_Y = -8193;
    /** Real time only: the key offset of traced entities (camera rays see their section, the game does not draw them). */
    public static final int TRACED_KEY_Y = 2 * ENTITY_KEY_Y;

    public float[] camera = new float[32];
    public int cameraMedium;           // material word of the medium around the camera (0 air)
    public double originX, originZ;
    public float exposure = 1f;
    public int width, height;
    public int atlasW, atlasH, pbrW, pbrH;
    public int atlasUvRows;            // atlas rows per unit v (0 = atlasH: no entity region)
    public int hdriW, hdriH;
    public float[] hdri;               // rgb, hdriW x hdriH (null: no HDRI)
    public ByteBuffer atlas, spec, normal;
    public final List<Section> sections = new ArrayList<>();

    /**
     * Override the medium for a moved or repaired view. Updates both the transport
     * material and the underwater flag used by the atmosphere and lens effects.
     * Zero is air. Otherwise the low byte is glass (1, 2), water (3) or ice (6).
     */
    public void setCameraMedium(int word) {
        int kind = word & 255;
        if (word != 0 && kind != 1 && kind != 2 && kind != 3 && kind != 6)
            throw new IllegalArgumentException("Expected air, glass, water or ice around the camera");
        camera = camera.clone();
        camera[19] = kind == 3 ? 1f : 0f;
        cameraMedium = word;
    }

    /** Entity texture region of a capture (recordings keep adding to it); not stored. */
    transient EntityAtlas entities;

    /** Publish a complete camera sample after presentation. The scratch lens
     * is reused by the next game frame. Internal consumers only read this copy. */
    record PresentedView(float[] lens, double originX, double originZ, float exposure,
                         int medium, LiveTiers tiers, LiveDisplay display) {
        PresentedView {
            lens = java.util.Arrays.copyOf(lens, Math.max(lens.length, BASE_CAMERA));
            lens[19] = (medium & 255) == 3 ? 1 : 0;
            display = display.inMedium(medium);
        }

        SceneSnapshot snapshot(int width, int height) {
            SceneSnapshot s = new SceneSnapshot();
            s.camera = lens.clone();
            s.camera[13] = (float)width / height;
            s.cameraMedium = medium;
            s.liveTiers = tiers;
            s.liveDisplay = display;
            s.originX = originX; s.originZ = originZ;
            s.exposure = exposure > 0 ? exposure : 1f;
            s.width = width; s.height = height;
            return s;
        }
    }

    /** Render thread: copies of the current scene around the camera (radius in sections). */
    static SceneSnapshot capture(int radius, int width, int height) { return capture(radius, width, height, 0); }

    /** reserveRows > 0: a fixed entity texture region (recordings add textures to it later); 0: as large as needed. */
    static SceneSnapshot capture(int radius, int width, int height, int reserveRows) {
        var view = SpectralClient.lastPresented;
        if (view == null) throw new IllegalStateException("no traced frame yet");
        SceneSnapshot s = view.snapshot(width, height);
        boolean maps;
        synchronized (SpectralClient.class) {
            s.atlasW = SpectralClient.tracedAtlasWidth; s.atlasH = SpectralClient.tracedAtlasHeight;
            if (s.atlasW == 0 || s.atlasH == 0) throw new IllegalStateException("block atlas not available yet");
            maps = SpectralClient.materialMaps;
        }
        s.sections.addAll(Scene.snapshot(radius));
        if (reserveRows == 0) {
            int near = s.sections.size();
            Scene.horizon.capture(s.sections);
            if (s.sections.size() > near) s.fitLandscape();
        }
        try {
            float[] h = NativeBridge.hdriData();
            if (h != null && h.length >= 2) {
                s.hdriW = (int)h[0]; s.hdriH = (int)h[1];
                s.hdri = java.util.Arrays.copyOfRange(h, 2, 2 + 3 * s.hdriW * s.hdriH);
            }
        } catch (RuntimeException | UnsatisfiedLinkError e) {
            SpectralClient.LOG.warn("Snapshot without the HDRI", e);
        }
        s.entities = EntityCapture.addTo(s, reserveRows, maps);
        return s;
    }

    /** Allocate each plane once after measuring the entity shelf. The live
     * and captured shelves can have different heights. */
    void readAtlas(int rows, boolean maps) {
        int w = atlasW, h = atlasH;
        atlas = EntityAtlas.plane(w, h, rows, 0);
        NativeBridge.copyAlbedo(w, h, 0, 0, w, h, 1, atlas);
        if (maps) {
            spec = EntityAtlas.plane(w, h, rows, 0x00000a28);
            normal = EntityAtlas.plane(w, h, rows, 0xffff8080);
            NativeBridge.copyPbr(w, h, spec, normal);
            pbrW = w;
            pbrH = h + rows;
        }
        atlasUvRows = rows > 0 ? h : 0;
        atlasH = h + rows;
    }

    /** Update the camera's directional ranges after changing the eye or cropping terrain.
     * No game classes or filesystem access. Older captures can opt in explicitly. */
    public boolean fitLandscape() {
        if (camera.length < Environment.FLOATS || camera[19] > .5f || ((int)camera[32] & 1) == 0)
            return false;
        var extent = new LandscapeExtent(originX + camera[0], originZ + camera[2]);
        for (var section : sections) extent.add(section);
        float[] distances = extent.ranges();
        Environment frame = Environment.from(camera);
        camera = (distances == null ? frame.landscape() : frame.landscape(distances)).snapshot();
        return distances != null;
    }

    public void save(Path file) throws IOException {
        validateFrame(camera, originX, originZ, exposure);
        RenderIO.bytes(width, height, 16);
        if (atlasUvRows < 0 || atlasUvRows > atlasH) throw new IOException("Invalid atlas row count");
        if (hdri != null && (hdriW > 16384 || hdriH > 16384)) throw new IOException("HDRI exceeds renderer limit");
        if ((spec == null) != (normal == null)) throw new IOException("Incomplete material maps");
        if (spec != null && (pbrW != atlasW || pbrH != atlasH)) throw new IOException("Map size differs from atlas");
        if (sections.size() > MAX_CHANGES) throw new IOException("Too many scene sections");
        RenderIO io = new RenderIO();
        LiveTiers tiers = liveTiers;
        if (tiers == null) throw new IOException("Missing live distance settings");
        LiveDisplay display = liveDisplay;
        int version = display != null ? VERSION : !tiers.equals(LiveTiers.DEFAULT) ? 5 : camera.length > BASE_CAMERA ? 4 : 3;
        // High-resolution maps can occupy hundreds of MiB. Independent gzip
        // members keep the same uncompressed fingerprint and bounded staging.
        long mapBytes = (long)atlasW * atlasH * (spec != null ? 12 : 4);
        RenderIO.checkpoint(file, mapBytes, out -> {
            out.writeInt(MAGIC);
            out.writeInt(version);
            out.writeDouble(originX); out.writeDouble(originZ); out.writeFloat(exposure);
            out.writeInt(width); out.writeInt(height);
            for (int i = 0; i < BASE_CAMERA; ++i) out.writeFloat(camera[i]);
            out.writeInt(cameraMedium);
            out.writeInt(atlasUvRows);
            out.writeInt(hdri == null ? 0 : hdriW); out.writeInt(hdri == null ? 0 : hdriH);
            if (hdri != null) {
                if (hdri.length != RenderIO.bytes(hdriW, hdriH, 3)) throw new IOException("Invalid HDRI size");
                for (float value : hdri) out.writeFloat(value);
            }
            if (atlas == null) throw new IOException("Missing albedo atlas");
            writeAtlas(io, out, atlasW, atlasH, atlas);
            writeAtlas(io, out, pbrW, pbrH, spec);
            writeAtlas(io, out, pbrW, pbrH, normal);
            out.writeInt(sections.size());
            for (Section s : sections) writeSection(io, out, s);
            if (version >= 4) {
                out.writeInt(camera.length);
                for (int i = BASE_CAMERA; i < camera.length; ++i) out.writeFloat(camera[i]);
            }
            if (version >= 5) tiers.write(out);
            if (version >= 6) display.write(out);
        });
    }

    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /** The fingerprint is of the uncompressed record, including textures, geometry and all extension data. */
    public record View(float[] camera, float exposure) {}

    /** Stream through the archive and verify its layout and CRC without allocating
     * any geometry, atlas or HDRI buffers. The camera extension is at the end. */
    public static View readView(Path file) throws IOException {
        SceneSnapshot scene = load(file, true);
        return new View(scene.camera, scene.exposure);
    }

    public static SceneSnapshot load(Path file) throws IOException {
        return load(file, false);
    }

    private static SceneSnapshot load(Path file, boolean viewOnly) throws IOException {
        RenderIO io = new RenderIO();
        MessageDigest digest = digest();
        try (var src = Files.newInputStream(file);
             var in = new DataInputStream(new BufferedInputStream(new DigestInputStream(
                     new GZIPInputStream(src, RenderIO.CHUNK), digest), RenderIO.CHUNK))) {
            if (in.readInt() != MAGIC) throw new IOException("Not a SpectralGI scene: " + file);
            int version = in.readInt();
            if (version < 1 || version > VERSION) throw new IOException("Unsupported scene version " + version);
            SceneSnapshot s = new SceneSnapshot();
            s.originX = in.readDouble(); s.originZ = in.readDouble(); s.exposure = in.readFloat();
            s.width = in.readInt(); s.height = in.readInt();
            RenderIO.bytes(s.width, s.height, 16);
            for (int i = 0; i < BASE_CAMERA; ++i) s.camera[i] = in.readFloat();
            s.cameraMedium = version >= 2 ? in.readInt() : s.camera[19] > .5f ? 3 : 0;
            if (version >= 3) {
                s.atlasUvRows = in.readInt();
                s.hdriW = in.readInt(); s.hdriH = in.readInt();
                if (s.hdriW != 0 || s.hdriH != 0) {
                    if (s.hdriW > 16384 || s.hdriH > 16384) throw new IOException("HDRI exceeds renderer limit");
                    int values = RenderIO.bytes(s.hdriW, s.hdriH, 3);
                    if (viewOnly) in.skipNBytes(4L * values);
                    else {
                        s.hdri = new float[values];
                        for (int i = 0; i < values; ++i) s.hdri[i] = in.readFloat();
                    }
                }
            }
            s.atlasW = in.readInt(); s.atlasH = in.readInt();
            if (s.atlasUvRows < 0 || s.atlasUvRows > s.atlasH) throw new IOException("Invalid atlas row count");
            s.atlas = io.sized(in, RenderIO.bytes(s.atlasW, s.atlasH, 4), viewOnly);
            s.pbrW = in.readInt(); s.pbrH = in.readInt();
            s.spec = readMap(io, in, s.pbrW, s.pbrH, viewOnly);
            if (in.readInt() != s.pbrW || in.readInt() != s.pbrH) throw new IOException("Mismatched material maps");
            s.normal = readMap(io, in, s.pbrW, s.pbrH, viewOnly);
            if (s.pbrW != 0 && (s.pbrW != s.atlasW || s.pbrH != s.atlasH))
                throw new IOException("Material maps do not match the albedo atlas");
            int count = sectionCount(in);
            for (int i = 0; i < count; ++i) {
                Section section = readSection(io, in, viewOnly);
                if (!viewOnly) s.sections.add(section);
            }
            if (version >= 4) {
                s.camera = java.util.Arrays.copyOf(s.camera, cameraSize(in.readInt()));
                for (int i = BASE_CAMERA; i < s.camera.length; ++i) s.camera[i] = in.readFloat();
            }
            if (version >= 5) s.liveTiers = LiveTiers.read(in);
            if (version >= 6) s.liveDisplay = LiveDisplay.read(in);
            validateFrame(s.camera, s.originX, s.originZ, s.exposure);
            if (in.read() != -1) throw new IOException("Unexpected data after scene");
            if (!viewOnly) s.fingerprint = HexFormat.of().formatHex(digest.digest());
            return s;
        }
    }

    static void validateFrame(float[] camera, double originX, double originZ, float exposure) throws IOException {
        if (camera == null) throw new IOException("Missing camera");
        cameraSize(camera.length);
        if (!Double.isFinite(originX) || !Double.isFinite(originZ) || !Float.isFinite(exposure))
            throw new IOException("Invalid camera origin or exposure");
        for (int i=0; i<camera.length; i++)
            if (!Float.isFinite(camera[i])) throw new IOException("Non-finite camera value " + i);
        try {
            if (camera.length - Environment.parameterCount(camera) > Environment.MAX_GRAPHICS_FLOATS)
                throw new IOException("Oversized graphics extension");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid scene environment", invalid);
        }
    }

    static int cameraSize(int n) throws IOException {
        if (n < BASE_CAMERA || n > MAX_CAMERA) throw new IOException("Invalid camera length " + n);
        return n;
    }

    private static ByteBuffer readMap(RenderIO io, DataInputStream in, int w, int h, boolean skip) throws IOException {
        if (w == 0 && h == 0 && in.readInt() == -1) return null;
        return io.sized(in, RenderIO.bytes(w, h, 4), skip);
    }

    private static void writeAtlas(RenderIO io, DataOutputStream out, int w, int h, ByteBuffer b) throws IOException {
        if (b == null) { out.writeInt(0); out.writeInt(0); out.writeInt(-1); return; }
        int n = RenderIO.bytes(w, h, 4);
        out.writeInt(w); out.writeInt(h); out.writeInt(n);
        io.write(out, b, n);
    }

    static final int MAX_CHANGES = 1 << 24;

    static int sectionCount(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > MAX_CHANGES) throw new IOException("Invalid section count " + n);
        return n;
    }

    static Section readSection(RenderIO io, DataInputStream in) throws IOException {
        return readSection(io, in, false);
    }

    private static Section readSection(RenderIO io, DataInputStream in, boolean skip) throws IOException {
        int x = in.readInt(), y = in.readInt(), z = in.readInt(), count = in.readInt();
        ByteBuffer buffer = io.sized(in, RenderIO.quadBytes(count), skip);
        return skip ? null : new Section(x, y, z, count, buffer);
    }

    static void writeSection(RenderIO io, DataOutputStream out, Section s) throws IOException {
        int length = RenderIO.quadBytes(s.count);
        out.writeInt(s.x); out.writeInt(s.y); out.writeInt(s.z); out.writeInt(s.count);
        out.writeInt(length);
        io.write(out, s.quads, length);
    }

    /** Replace the entire real-time scene, including any HDRI. Call after NativeBridge.load()
     *  in a headless process. Never call this while the game owns the active renderer. */
    public void uploadRealtime() { uploadRealtime(liveTiers); }

    void uploadRealtime(LiveTiers tiers) {
        NativeBridge.reset();
        tiers.apply();
        NativeBridge.origin(originX, originZ);
        NativeBridge.atlas(atlasW, atlasH, atlas);
        NativeBridge.atlasRows(atlasUvRows);
        NativeBridge.realtimeHdri(hdri == null ? 0 : hdriW, hdri == null ? 0 : hdriH, hdri);
        if (spec != null && normal != null && pbrW == atlasW && pbrH == atlasH)
            NativeBridge.pbrAtlas(pbrW, pbrH, spec, normal);
        for (Section s : sections) if (s.count > 0) ReplayGeometry.upload(s);
    }

    /**
     * Replaces the scene of the private offline renderer after {@link NativeBridge#loadOffline()}.
     * Call on the single owner thread of a headless process, between jobs. This resets native
     * offline history. Do not call while a queue worker, cinema render or CPU job is active.
     * The camera, film and estimator settings are passed separately to offlineBegin.
     */
    public void uploadOffline() {
        NativeBridge.offlineReset();
        NativeBridge.offlineOrigin(originX, originZ);
        NativeBridge.offlineAtlas(atlasW, atlasH, atlas);
        NativeBridge.offlineAtlasRows(atlasUvRows);
        NativeBridge.offlineHdri(hdri == null ? 0 : hdriW, hdri == null ? 0 : hdriH, hdri);
        if (spec != null && normal != null && pbrW == atlasW && pbrH == atlasH) NativeBridge.offlinePbr(pbrW, pbrH, spec, normal);
        for (Section s : sections) NativeBridge.offlineSection(s.x, s.y, s.z, s.quads, s.count);
    }
}
