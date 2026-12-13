package dev.spectralgi;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Everything the offline renderer needs to trace a captured moment without the game: the packed section
 * quads (exactly as uploaded, shared-face media included), the block atlas and PBR atlases, the camera
 * block (relative to the floating origin) and the exposure at capture time. Stored gzip-compressed.
 */
public final class SceneSnapshot {
    // "SGSN"; 2 adds the camera medium; 3 adds the HDRI (normalised, as the real-time renderer used it) and the block
    // atlas height per unit v (entity textures are appended below the block atlas; its own UVs stay valid)
    private static final int MAGIC = 0x4E534753, VERSION = 3;
    public record Section(int x, int y, int z, int count, ByteBuffer quads) {}
    /** Section keys of entity quads: the terrain key's y + ENTITY_KEY_Y (native keyY() maps it back). */
    public static final int ENTITY_KEY_Y = 8192;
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

    /** Entity texture region of a capture (recordings keep adding to it); not stored. */
    transient EntityCapture.Region entities;

    /** Render thread: copies of the current scene around the camera (radius in sections). */
    static SceneSnapshot capture(int radius, int width, int height) { return capture(radius, width, height, 0); }

    /** reserveRows > 0: a fixed entity texture region (recordings add textures to it later); 0: as large as needed. */
    static SceneSnapshot capture(int radius, int width, int height, int reserveRows) {
        SceneSnapshot s = new SceneSnapshot();
        float[] lens = SpectralClient.lastLens;
        if (lens == null) throw new IllegalStateException("no traced frame yet");
        System.arraycopy(lens, 0, s.camera, 0, Math.min(32, lens.length));
        s.camera[13] = (float)width / height;
        s.cameraMedium = CameraMedium.current();
        s.originX = SpectralClient.lastOriginX; s.originZ = SpectralClient.lastOriginZ;
        s.exposure = SpectralClient.lastExposure > 0 ? SpectralClient.lastExposure : 1f;
        s.width = width; s.height = height;
        synchronized (SpectralClient.class) {
            if (SpectralClient.atlasCopy == null) throw new IllegalStateException("block atlas not available yet");
            s.atlasW = SpectralClient.atlasCopyW; s.atlasH = SpectralClient.atlasCopyH; s.atlas = copy(SpectralClient.atlasCopy);
            if (SpectralClient.specCopy != null) {
                s.pbrW = s.atlasW; s.pbrH = s.atlasH; s.spec = copy(SpectralClient.specCopy); s.normal = copy(SpectralClient.normalCopy);
            }
        }
        s.sections.addAll(Scene.snapshot(radius));
        try {
            float[] h = NativeBridge.hdriData();
            if (h != null && h.length >= 2) {
                s.hdriW = (int)h[0]; s.hdriH = (int)h[1];
                s.hdri = java.util.Arrays.copyOfRange(h, 2, 2 + 3 * s.hdriW * s.hdriH);
            }
        } catch (RuntimeException | UnsatisfiedLinkError e) {
            SpectralClient.LOG.warn("Snapshot without the HDRI", e);
        }
        s.entities = EntityCapture.addTo(s, reserveRows);
        return s;
    }

    private static ByteBuffer copy(ByteBuffer b) {
        ByteBuffer d = ByteBuffer.allocateDirect(b.capacity()).order(ByteOrder.nativeOrder());
        ByteBuffer src = b.duplicate(); src.clear(); d.put(src); d.flip();
        return d;
    }

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(file), 1 << 16)))) {
            out.writeInt(MAGIC); out.writeInt(VERSION);
            out.writeDouble(originX); out.writeDouble(originZ); out.writeFloat(exposure);
            out.writeInt(width); out.writeInt(height);
            for (float c : camera) out.writeFloat(c);
            out.writeInt(cameraMedium);
            out.writeInt(atlasUvRows);
            out.writeInt(hdri == null ? 0 : hdriW); out.writeInt(hdri == null ? 0 : hdriH);
            if (hdri != null) for (int i = 0; i < 3 * hdriW * hdriH; ++i) out.writeFloat(hdri[i]);
            writeBuffer(out, atlasW, atlasH, atlas);
            writeBuffer(out, pbrW, pbrH, spec); writeBuffer(out, pbrW, pbrH, normal);
            out.writeInt(sections.size());
            for (Section s : sections) { out.writeInt(s.x); out.writeInt(s.y); out.writeInt(s.z); out.writeInt(s.count); writeBytes(out, s.quads); }
        }
    }

    static SceneSnapshot load(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file), 1 << 16)))) {
            if (in.readInt() != MAGIC) throw new IOException("not a SpectralGI scene: " + file);
            int version = in.readInt();
            if (version < 1 || version > VERSION) throw new IOException("unsupported scene version: " + file);
            SceneSnapshot s = new SceneSnapshot();
            s.originX = in.readDouble(); s.originZ = in.readDouble(); s.exposure = in.readFloat();
            s.width = in.readInt(); s.height = in.readInt();
            for (int i = 0; i < 32; ++i) s.camera[i] = in.readFloat();
            s.cameraMedium = version >= 2 ? in.readInt() : s.camera[19] > .5f ? 3 : 0;
            if (version >= 3) {
                s.atlasUvRows = in.readInt();
                s.hdriW = in.readInt(); s.hdriH = in.readInt();
                if (s.hdriW > 0 && s.hdriH > 0) {
                    s.hdri = new float[3 * s.hdriW * s.hdriH];
                    for (int i = 0; i < s.hdri.length; ++i) s.hdri[i] = in.readFloat();
                }
            }
            s.atlasW = in.readInt(); s.atlasH = in.readInt(); s.atlas = readBytes(in);
            s.pbrW = in.readInt(); s.pbrH = in.readInt(); s.spec = readBytes(in);
            in.readInt(); in.readInt(); s.normal = readBytes(in);
            int n = in.readInt();
            for (int i = 0; i < n; ++i) {
                int x = in.readInt(), y = in.readInt(), z = in.readInt(), count = in.readInt();
                s.sections.add(new Section(x, y, z, count, readBytes(in)));
            }
            return s;
        }
    }

    /** Sends the scene to the native offline instance. */
    void upload() {
        NativeBridge.offlineReset();
        NativeBridge.offlineOrigin(originX, originZ);
        NativeBridge.offlineAtlas(atlasW, atlasH, atlas);
        NativeBridge.offlineAtlasRows(atlasUvRows);
        NativeBridge.offlineHdri(hdri == null ? 0 : hdriW, hdri == null ? 0 : hdriH, hdri);
        if (spec != null && normal != null && pbrW == atlasW && pbrH == atlasH) NativeBridge.offlinePbr(pbrW, pbrH, spec, normal);
        for (Section s : sections) NativeBridge.offlineSection(s.x, s.y, s.z, s.quads, s.count);
    }

    private static void writeBuffer(DataOutputStream out, int w, int h, ByteBuffer b) throws IOException {
        out.writeInt(b == null ? 0 : w); out.writeInt(b == null ? 0 : h); writeBytes(out, b);
    }
    private static void writeBytes(DataOutputStream out, ByteBuffer b) throws IOException {
        if (b == null) { out.writeInt(-1); return; }
        ByteBuffer src = b.duplicate(); src.clear();
        byte[] bytes = new byte[src.remaining()]; src.get(bytes);
        out.writeInt(bytes.length); out.write(bytes);
    }
    private static ByteBuffer readBytes(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0) return null;
        byte[] bytes = new byte[n]; in.readFully(bytes);
        ByteBuffer b = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); b.put(bytes); b.flip();
        return b;
    }
}
