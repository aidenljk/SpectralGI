package dev.spectralgi;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Recording and cinematic rendering.
 *  - A recording (spectralgi/recordings/<name>/) holds a base scene snapshot plus a persistent per-frame stream
 *    (frames.bin.gz): time, camera block, floating origin, exposure, and every section that changed since the
 *    previous frame (packed quads), so the scene state at any frame can be replayed exactly.
 *  - A keyframe track (track.txt: time x y z yaw pitch fov per line) can replace the recorded camera; positions
 *    use Catmull-Rom splines, angles are unwrapped and interpolated the same way (editable in CinemaScreen).
 *  - Rendering a recording renders every output frame offline at the recording's frame rate, writes raw EXRs and,
 *    with the temporal denoiser, feeds each frame's motion (previous camera) and the previous denoised frame.
 */
final class Cinema {
    static final Path RECORDINGS = RenderQueue.ROOT.resolve("recordings");

    record Keyframe(float time, double x, double y, double z, float yaw, float pitch, float fov) {}
    record Frame(float time, float[] camera, double originX, double originZ, float exposure, List<SceneSnapshot.Section> changed) {}

    // ---- recording (render thread)
    private static DataOutputStream stream;
    private static Path recording;
    private static long recordStart;
    private static int recordedFrames;
    static final List<SceneSnapshot.Section> pendingChanges = new ArrayList<>();
    // Entities: the base snapshot reserves ENTITY_ROWS atlas rows; textures that appear later (a skin that loads, a mob
    // that walks in) are placed there and written to textures.bin.gz with the time they appeared. The entity section is
    // a changed section in every frame in which it changed; moving to another key deletes the old one (count 0).
    static final int ENTITY_ROWS = 512;
    private static EntityCapture.Region entityRegion;
    private static DataOutputStream textureStream;
    private static int[] entityKey;
    private static int entityHash;

    static boolean recording() { return stream != null; }

    static void startRecording(int radius, int width, int height) throws IOException {
        if (stream != null) return;
        final String base0 = "rec-" + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        String name = base0;
        for (int n = 2; Files.exists(RECORDINGS.resolve(name)); ++n) name = base0 + "-" + n;     // two within a second
        recording = RECORDINGS.resolve(name);
        Files.createDirectories(recording);
        SceneSnapshot base = SceneSnapshot.capture(radius, width, height, ENTITY_ROWS);
        base.save(recording.resolve("base.sgscene"));
        entityRegion = base.entities; entityKey = null; entityHash = 0;
        for (SceneSnapshot.Section s : base.sections)
            if (s.y() >= SceneSnapshot.ENTITY_KEY_Y / 2) { entityKey = new int[]{s.x(), s.y(), s.z()}; entityHash = hash(s.quads()); }
        stream = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(recording.resolve("frames.bin.gz")), 1 << 16)));
        textureStream = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(recording.resolve("textures.bin.gz")), 1 << 16)));
        recordStart = System.nanoTime();
        recordedFrames = 0;
        synchronized (pendingChanges) { pendingChanges.clear(); }
    }

    private static int hash(java.nio.ByteBuffer b) { return b == null ? 0 : b.duplicate().clear().hashCode(); }

    /** Entities of this frame into the pending changes, new textures into textures.bin.gz (render thread). */
    private static void recordEntities(float time) throws IOException {
        if (entityRegion == null) return;
        EntityCapture.Frame f = EntityCapture.capture(entityRegion);
        if (f == null) return;
        for (EntityCapture.Patch p : entityRegion.patches) {
            textureStream.writeFloat(time); textureStream.writeInt(p.x()); textureStream.writeInt(p.y());
            textureStream.writeInt(p.w()); textureStream.writeInt(p.h()); textureStream.write(p.rgba());
        }
        entityRegion.patches.clear();
        int[] key = {f.keyX(), f.keyY(), f.keyZ()};
        boolean moved = entityKey != null && !java.util.Arrays.equals(entityKey, key);
        synchronized (pendingChanges) {
            if (moved || (entityKey != null && f.section() == null))
                pendingChanges.add(new SceneSnapshot.Section(entityKey[0], entityKey[1], entityKey[2], 0, java.nio.ByteBuffer.allocateDirect(0)));
            if (f.section() != null) {
                int h = hash(f.section().quads());
                if (moved || entityKey == null || h != entityHash) pendingChanges.add(f.section());
                entityHash = h; entityKey = key;
            } else { entityKey = null; entityHash = 0; }
        }
    }

    record TimedPatch(float time, EntityCapture.Patch patch) {}
    static List<TimedPatch> readTextures(Path dir) throws IOException {
        List<TimedPatch> out = new ArrayList<>();
        Path file = dir.resolve("textures.bin.gz");
        if (!Files.exists(file)) return out;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file), 1 << 16)))) {
            while (true) {
                float time;
                try { time = in.readFloat(); } catch (EOFException e) { break; }
                int x = in.readInt(), y = in.readInt(), w = in.readInt(), h = in.readInt();
                byte[] rgba = new byte[w * h * 4]; in.readFully(rgba);
                out.add(new TimedPatch(time, new EntityCapture.Patch(x, y, w, h, rgba)));
            }
        } catch (EOFException e) { /* recording cut short: the complete patches are kept */ }
        return out;
    }

    /** Called once per traced frame while recording: camera, environment and the sections changed since. */
    static void recordFrame(float[] camera, double originX, double originZ, float exposure) {
        if (stream == null || camera == null) return;
        try {
            float time = (System.nanoTime() - recordStart) * 1e-9f;
            recordEntities(time);
            stream.writeFloat(time);
            for (int i = 0; i < 32; ++i) stream.writeFloat(i < camera.length ? camera[i] : 0f);
            stream.writeDouble(originX); stream.writeDouble(originZ); stream.writeFloat(exposure);
            List<SceneSnapshot.Section> changed;
            synchronized (pendingChanges) { changed = new ArrayList<>(pendingChanges); pendingChanges.clear(); }
            stream.writeInt(changed.size());
            for (SceneSnapshot.Section s : changed) {
                stream.writeInt(s.x()); stream.writeInt(s.y()); stream.writeInt(s.z()); stream.writeInt(s.count());
                java.nio.ByteBuffer b = s.quads().duplicate(); b.clear();
                byte[] bytes = new byte[b.remaining()]; b.get(bytes);
                stream.writeInt(bytes.length); stream.write(bytes);
            }
            ++recordedFrames;
        } catch (IOException e) {
            SpectralClient.LOG.warn("Recording failed", e);
            stopRecording();
        }
    }

    static Path stopRecording() {
        Path done = recording;
        try { if (stream != null) stream.close(); } catch (IOException ignored) {}
        try { if (textureStream != null) textureStream.close(); } catch (IOException ignored) {}
        stream = null; recording = null; textureStream = null; entityRegion = null;
        return done;
    }

    static List<Frame> readFrames(Path dir) throws IOException {
        List<Frame> frames = new ArrayList<>();
        Path file = dir.resolve("frames.bin.gz");
        if (!Files.exists(file)) return frames;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file), 1 << 16)))) {
            while (true) {
                float time;
                try { time = in.readFloat(); } catch (EOFException e) { break; }
                float[] camera = new float[32];
                for (int i = 0; i < 32; ++i) camera[i] = in.readFloat();
                double ox = in.readDouble(), oz = in.readDouble(); float exposure = in.readFloat();
                int n = in.readInt();
                List<SceneSnapshot.Section> changed = new ArrayList<>(n);
                for (int i = 0; i < n; ++i) {
                    int x = in.readInt(), y = in.readInt(), z = in.readInt(), count = in.readInt(), bytes = in.readInt();
                    byte[] data = new byte[bytes]; in.readFully(data);
                    java.nio.ByteBuffer b = java.nio.ByteBuffer.allocateDirect(bytes).order(java.nio.ByteOrder.nativeOrder());
                    b.put(data).flip();
                    changed.add(new SceneSnapshot.Section(x, y, z, count, b));
                }
                frames.add(new Frame(time, camera, ox, oz, exposure, changed));
            }
        }
        return frames;
    }

    // ---- keyframe track
    static List<Keyframe> readTrack(Path dir) throws IOException {
        List<Keyframe> keys = new ArrayList<>();
        Path file = dir.resolve("track.txt");
        if (!Files.exists(file)) return keys;
        for (String line : Files.readAllLines(file)) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 7 || f[0].startsWith("#")) continue;
            keys.add(new Keyframe(Float.parseFloat(f[0]), Double.parseDouble(f[1]), Double.parseDouble(f[2]), Double.parseDouble(f[3]),
                                  Float.parseFloat(f[4]), Float.parseFloat(f[5]), Float.parseFloat(f[6])));
        }
        keys.sort((a, b) -> Float.compare(a.time(), b.time()));
        return keys;
    }

    static void writeTrack(Path dir, List<Keyframe> keys) throws IOException {
        StringBuilder sb = new StringBuilder("# time x y z yaw pitch fov (Catmull-Rom)\n");
        for (Keyframe k : keys) sb.append(String.format(java.util.Locale.ROOT, "%.4f %.5f %.5f %.5f %.4f %.4f %.4f%n", k.time(), k.x(), k.y(), k.z(), k.yaw(), k.pitch(), k.fov()));
        Files.writeString(dir.resolve("track.txt"), sb);
    }

    private static double catmull(double p0, double p1, double p2, double p3, double t) {
        double t2 = t * t, t3 = t2 * t;
        return .5 * (2 * p1 + (-p0 + p2) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t2 + (-p0 + 3 * p1 - 3 * p2 + p3) * t3);
    }

    /** Camera block at `time` from the keyframes (absolute position; the caller rebases to the origin). */
    static double[] evaluate(List<Keyframe> keys, float time) {
        int n = keys.size();
        if (n == 0) return null;
        int i = 0;
        while (i < n - 2 && keys.get(i + 1).time() <= time) ++i;
        Keyframe k1 = keys.get(i), k2 = keys.get(Math.min(n - 1, i + 1));
        Keyframe k0 = keys.get(Math.max(0, i - 1)), k3 = keys.get(Math.min(n - 1, i + 2));
        double span = Math.max(1e-6, k2.time() - k1.time()), t = Math.min(1, Math.max(0, (time - k1.time()) / span));
        if (n == 1) t = 0;
        // yaw unwrapped around k1 (179 -> -179 is a 2 degree turn, not 358 degrees the long way round)
        double y1 = k1.yaw(), y0 = y1 + wrap(k0.yaw() - y1), y2 = y1 + wrap(k2.yaw() - y1), y3 = y2 + wrap(k3.yaw() - y2);
        return new double[]{catmull(k0.x(), k1.x(), k2.x(), k3.x(), t), catmull(k0.y(), k1.y(), k2.y(), k3.y(), t),
                            catmull(k0.z(), k1.z(), k2.z(), k3.z(), t), catmull(y0, y1, y2, y3, t),
                            catmull(k0.pitch(), k1.pitch(), k2.pitch(), k3.pitch(), t), catmull(k0.fov(), k1.fov(), k2.fov(), k3.fov(), t)};
    }
    /** An angle difference in degrees mapped to (-180, 180]. */
    private static double wrap(double d) { d = ((d + 180) % 360 + 360) % 360 - 180; return d == -180 ? 180 : d; }

    /** Rewrites the camera basis of `block` for a keyframe pose (yaw/pitch in degrees, Minecraft convention). */
    static void applyPose(float[] block, double[] pose, double originX, double originZ) {
        block[0] = (float)(pose[0] - originX); block[1] = (float)pose[1]; block[2] = (float)(pose[2] - originZ);
        double yaw = Math.toRadians(pose[3]), pitch = Math.toRadians(pose[4]);
        double fx = -Math.sin(yaw) * Math.cos(pitch), fy = -Math.sin(pitch), fz = Math.cos(yaw) * Math.cos(pitch);
        double rx = -Math.cos(yaw), rz = -Math.sin(yaw);                  // right = forward x world up
        // up = right x forward (yaw = pitch = 0: right (-1,0,0), forward (0,0,1) -> up (0,1,0))
        double ux = 0 * fz - rz * fy, uy = rz * fx - rx * fz, uz = rx * fy - 0 * fx;
        block[3] = (float)fx; block[4] = (float)fy; block[5] = (float)fz;
        block[6] = (float)rx; block[7] = 0f; block[8] = (float)rz;
        block[9] = (float)ux; block[10] = (float)uy; block[11] = (float)uz;
        block[12] = (float)Math.tan(Math.toRadians(pose[5]) * .5);
    }

    /** Raw frame data for a post-process denoiser (-Dspectralgi.cinemaAov=true): little-endian int w, h, float exposure,
     *  then beauty (3wh), albedo (3wh), camera-space normal (3wh), motion (4wh) floats in the renderer row order (bottom row first). */
    static void writeAov(Path file, int w, int h, RenderQueue.Accumulation acc, float[] viewNormal, float exposure) throws IOException {
        writeAov(file, w, h, acc, viewNormal, exposure, null, null, null);
    }
    /** With Ray Reconstruction data (-Dspectralgi.cinemaRr) the dump continues after the motion plane (readers of the
     *  plain layout stop before it): int RR_MAGIC, float jitter x, y (the frame's sub-pixel sample position, 0..1), the
     *  camera block (CAMERA_FLOATS), then specular albedo (rgb) + roughness per pixel (4wh), the first surface's means. */
    static void writeAov(Path file, int w, int h, RenderQueue.Accumulation acc, float[] viewNormal, float exposure,
                         float[] jitter, float[] camera, float[] specRough) throws IOException {
        int n = w * h;
        boolean rr = jitter != null && camera != null && specRough != null;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(12 + 4 * 13 * n + (rr ? 12 + 4 * CAMERA_FLOATS + 16 * n : 0))
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(w).putInt(h).putFloat(exposure);
        for (float[] plane : new float[][]{acc.beauty(), acc.albedo(), viewNormal}) for (int i = 0; i < 3 * n; ++i) b.putFloat(plane[i]);
        float[] m = acc.motion();
        for (int i = 0; i < 4 * n; ++i) b.putFloat(m != null && i < m.length ? m[i] : 0f);
        if (rr) {
            b.putInt(RR_MAGIC).putFloat(jitter[0]).putFloat(jitter[1]);
            for (int i = 0; i < CAMERA_FLOATS; ++i) b.putFloat(i < camera.length ? camera[i] : 0f);
            for (int i = 0; i < 4 * n; ++i) b.putFloat(specRough[i]);
        }
        Files.write(file, b.array());
    }
    static final int RR_MAGIC = 0x31305252;          // "RR01"
    static final int CAMERA_FLOATS = 32;

    static final boolean RESUME = Boolean.getBoolean("spectralgi.cinemaResume");
    /** -Dspectralgi.cinemaRr=<output scale> (1 = DLAA, 1.5 = Quality, 2 = Performance ...): frames for the Ray Reconstruction
     *  post-process (tools/promo/RrDenoise.java): each frame is rendered with one sub-pixel jitter of the Halton (2, 3)
     *  sequence NVIDIA recommends (8 x scale^2 phases), and its .aov dump (with -Dspectralgi.cinemaAov=true) carries the
     *  jitter, the camera and the specular albedo / roughness guides. 0 (default): off. */
    static final float RR_SCALE = Float.parseFloat(System.getProperty("spectralgi.cinemaRr", "0"));
    /** -Dspectralgi.cinemaRrFilter=<radius>: pixel filter of Ray Reconstruction frames. Default .5, the box: RR wants each
     *  pixel to be the image at its jittered position (the real-time pass gives it point samples) and resamples the
     *  history itself; the job's Gaussian (radius 1.5, sigma .75 px) blurred every frame before RR blurred it again. */
    static final float RR_FILTER = Float.parseFloat(System.getProperty("spectralgi.cinemaRrFilter", ".5"));

    static float halton(int i, int base) {
        float f = 1, r = 0;
        for (; i > 0; i /= base) { f /= base; r += f * (i % base); }
        return r;
    }

    /** Means of the specular AOV (r, g, b, roughness per pixel) of the frame just rendered (GPU sums / sample counts). */
    private static float[] specularMeans(int w, int h) {
        int n = w * h;
        java.nio.ByteBuffer spec = java.nio.ByteBuffer.allocateDirect(16 * n).order(java.nio.ByteOrder.nativeOrder());
        java.nio.ByteBuffer alb = java.nio.ByteBuffer.allocateDirect(16 * n).order(java.nio.ByteOrder.nativeOrder());
        NativeBridge.offlineReadSpecular(spec);
        NativeBridge.offlineRead(null, null, alb, null, null);
        java.nio.FloatBuffer s = spec.asFloatBuffer(), a = alb.asFloatBuffer();
        float[] out = new float[4 * n];
        for (int i = 0; i < n; ++i) {
            float count = a.get(4 * i + 3);
            if (count > 0) for (int c = 0; c < 4; ++c) out[4 * i + c] = s.get(4 * i + c) / count;
            else out[4 * i + 3] = 1f;
        }
        return out;
    }

    // ---- offline rendering of a recording (queue worker thread)
    static void render(RenderQueue.Job job, BooleanSupplier stop) throws IOException {
        try { renderFrames(job, stop); }
        finally { if (RR_SCALE > 0) NativeBridge.offlineFilm(0f, 0f, false); }   // also after a failure: photos stay unshifted
    }

    private static void renderFrames(RenderQueue.Job job, BooleanSupplier stop) throws IOException {
        Path dir = job.scene;                          // a recording directory
        SceneSnapshot base = SceneSnapshot.load(dir.resolve("base.sgscene"));
        List<Frame> frames = readFrames(dir);
        List<Keyframe> track = readTrack(dir);
        List<TimedPatch> textures = readTextures(dir);          // entity textures that appeared while recording
        int texturesApplied = 0;
        OfflineSettings s = job.settings.copy();            // what this run uses, whatever an open editor does
        if (RR_SCALE > 0) s.filterRadius = RR_FILTER;
        int w = s.width > 0 ? s.width : base.width, h = s.height > 0 ? s.height : base.height;
        base.upload();
        // a track of one key is a fixed camera over the whole recording (its time alone cut the clip to one frame)
        float duration = track.size() >= 2 ? track.get(track.size() - 1).time()
                : !frames.isEmpty() ? Math.max(frames.get(frames.size() - 1).time(), track.isEmpty() ? 0 : track.get(0).time())
                : track.isEmpty() ? 0 : track.get(0).time();
        int count = Math.max(1, (int)Math.floor(duration * s.fps) + 1);
        float[] previous = null;
        double previousOx = 0, previousOz = 0;
        float[] previousDenoised = null;
        RenderQueue.Accumulation last = null;
        int applied = 0, rendered = 0;
        Path out = job.output();
        Files.createDirectories(out);
        for (int f = 0; f < count && !stop.getAsBoolean(); ++f) {
            float time = f / (float)s.fps;
            // Replay the recorded scene state up to this time (section changes are persistent).
            Frame state = null;
            while (applied < frames.size() && frames.get(applied).time() <= time + 1e-4f) {
                state = frames.get(applied++);
                // count 0: the section was deleted while recording (its last block mined): removed here as well
                for (SceneSnapshot.Section c : state.changed()) NativeBridge.offlineSection(c.x(), c.y(), c.z(), c.quads(), c.count());
            }
            if (texturesApplied < textures.size() && textures.get(texturesApplied).time() <= time + 1e-4f && base.atlasUvRows > 0) {
                List<EntityCapture.Patch> now = new ArrayList<>();
                while (texturesApplied < textures.size() && textures.get(texturesApplied).time() <= time + 1e-4f) now.add(textures.get(texturesApplied++).patch());
                EntityCapture.applyPatches(base.atlas, base.atlasW, base.atlasUvRows, now);
                NativeBridge.offlineAtlas(base.atlasW, base.atlasH, base.atlas);
                NativeBridge.offlineAtlasRows(base.atlasUvRows);
            }
            Frame cameraFrame = state != null ? state : (applied > 0 ? frames.get(applied - 1) : null);
            float[] camera = (cameraFrame != null ? cameraFrame.camera() : base.camera).clone();
            double ox = cameraFrame != null ? cameraFrame.originX() : base.originX, oz = cameraFrame != null ? cameraFrame.originZ() : base.originZ;
            if (!track.isEmpty()) applyPose(camera, evaluate(track, time), ox, oz);
            camera[13] = (float)w / h;
            NativeBridge.offlineOrigin(ox, oz);
            // Camera medium from the replayed scene at the camera position. Recorded frames keep the game's
            // under-water flag (the point query only refines the water's tint, or finds glass / ice in air);
            // a keyframe track moves the camera freely, so the query alone decides.
            int found = NativeBridge.offlineMediumAt(camera[0], camera[1], camera[2]);
            boolean foundWater = (found & 255) == 3, baseWater = (base.cameraMedium & 255) == 3;
            int medium;
            if (!track.isEmpty()) medium = found;
            else if (camera[19] > .5f) medium = foundWater ? found : baseWater ? base.cameraMedium : 3;
            else medium = foundWater ? 0 : found;
            camera[19] = (medium & 255) == 3 ? 1f : 0f;
            // previous camera in this frame's origin (motion vectors / temporal denoiser across an origin move)
            float[] prev = previous == null ? null : previous.clone();
            if (prev != null) { prev[0] += (float)(previousOx - ox); prev[2] += (float)(previousOz - oz); }
            // -Dspectralgi.cinemaResume=true: frames whose last output file exists are kept (a stopped / crashed run continues)
            if (RESUME) {
                String done = String.format("frame-%05d", f) + (s.png ? ".png" : Boolean.getBoolean("spectralgi.cinemaAov") ? ".aov" : ".exr");
                if (Files.exists(out.resolve(done))) {
                    previous = camera; previousOx = ox; previousOz = oz;
                    job.progress = (f + 1) / (double)count;
                    continue;
                }
            }
            // Adaptive across frames: guides and tile decisions carry over; every 24th frame decides again (keeping guides)
            NativeBridge.offlineWarmAdaptive(!s.adaptive || rendered++ == 0 ? 0 : f % 24 == 0 ? 2 : 1);
            float[] jitter = null;
            if (RR_SCALE > 0) {
                int phases = Math.max(8, (int)Math.ceil(8 * RR_SCALE * RR_SCALE));
                jitter = new float[]{halton(f % phases + 1, 2), halton(f % phases + 1, 3)};
            }
            NativeBridge.offlineFilm(jitter != null ? jitter[0] - .5f : 0f, jitter != null ? jitter[1] - .5f : 0f, jitter != null);
            NativeBridge.offlineBegin(w, h, s.toNative(medium), camera, prev, true);
            RenderQueue.Accumulation acc = RenderQueue.progressive(job, w, h, s);
            last = acc;
            String name = String.format("frame-%05d", f);
            ExrWriter.write(out.resolve(name + ".exr"), w, h, acc.beauty());
            float[] viewNormal = NativeDenoise.cameraSpace(acc.normal(), camera);
            if (Boolean.getBoolean("spectralgi.cinemaAov")) writeAov(out.resolve(name + ".aov"), w, h, acc, viewNormal,
                    cameraFrame != null ? cameraFrame.exposure() : base.exposure,
                    jitter, jitter != null ? camera : null, jitter != null ? specularMeans(w, h) : null);
            float[] shown = acc.beauty();
            if (s.denoiser == OfflineSettings.Denoiser.OPTIX_TEMPORAL) {
                shown = NativeDenoise.temporal(w, h, acc.beauty(), acc.albedo(), viewNormal, acc.motion(), previousDenoised, f == 0);
                previousDenoised = shown;
            } else if (s.denoiser == OfflineSettings.Denoiser.OIDN) {
                shown = RenderQueue.denoise(w, h, acc.beauty(), acc.albedo(), acc.normal());
            }
            if (s.png) {
                float[] display = RenderQueue.displayLinear(shown, w, h, cameraFrame != null ? cameraFrame.exposure() : base.exposure, s.look);
                RenderQueue.writePng(out.resolve(name + ".png"), w, h, display, 1f);
                RenderQueue.PostHook hook = RenderQueue.postHook;
                if (hook != null && !s.shaderPack.isEmpty())
                    hook.apply(out.resolve(name + "-post.png"), w, h, display, 1f, s.shaderPack, new RenderQueue.PostView(RenderQueue.depthOf(acc, w, h), camera));
            }
            // without PNGs the denoised frames are delivered as EXR (they existed only inside the PNGs before)
            else if (s.denoiser != OfflineSettings.Denoiser.NONE) ExrWriter.write(out.resolve(name + "-denoised.exr"), w, h, shown);
            previous = camera; previousOx = ox; previousOz = oz;
            job.progress = (f + 1) / (double)count;
        }
        NativeBridge.offlineWarmAdaptive(0);
        // effective parameters (of the last frame) plus the sequence; raw frames are the reference, PNGs are denoised
        String manifest = last != null ? RenderQueue.manifest(base, last, w, h, s).replaceAll("(?m)^raw=.*\\R", "")
                                       : "estimator=" + s.estimator() + "\n";
        Files.writeString(out.resolve("render.txt"), manifest + String.format(java.util.Locale.ROOT,
                "frames=%d%nfps=%d%nframes_raw=frame-NNNNN.exr%nframes_shown=%s (%s)%n", count, s.fps,
                s.png ? "frame-NNNNN.png" : s.denoiser != OfflineSettings.Denoiser.NONE ? "frame-NNNNN-denoised.exr" : "frame-NNNNN.exr", s.denoiser));
    }
}
