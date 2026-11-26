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

    static boolean recording() { return stream != null; }

    static void startRecording(int radius, int width, int height) throws IOException {
        if (stream != null) return;
        String name = "rec-" + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        recording = RECORDINGS.resolve(name);
        Files.createDirectories(recording);
        SceneSnapshot base = SceneSnapshot.capture(radius, width, height);
        base.save(recording.resolve("base.sgscene"));
        stream = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(recording.resolve("frames.bin.gz")), 1 << 16)));
        recordStart = System.nanoTime();
        recordedFrames = 0;
        synchronized (pendingChanges) { pendingChanges.clear(); }
    }

    /** Called once per traced frame while recording: camera, environment and the sections changed since. */
    static void recordFrame(float[] camera, double originX, double originZ, float exposure) {
        if (stream == null || camera == null) return;
        try {
            stream.writeFloat((System.nanoTime() - recordStart) * 1e-9f);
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
        stream = null; recording = null;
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
        return new double[]{catmull(k0.x(), k1.x(), k2.x(), k3.x(), t), catmull(k0.y(), k1.y(), k2.y(), k3.y(), t),
                            catmull(k0.z(), k1.z(), k2.z(), k3.z(), t), catmull(k0.yaw(), k1.yaw(), k2.yaw(), k3.yaw(), t),
                            catmull(k0.pitch(), k1.pitch(), k2.pitch(), k3.pitch(), t), catmull(k0.fov(), k1.fov(), k2.fov(), k3.fov(), t)};
    }

    /** Rewrites the camera basis of `block` for a keyframe pose (yaw/pitch in degrees, Minecraft convention). */
    static void applyPose(float[] block, double[] pose, double originX, double originZ) {
        block[0] = (float)(pose[0] - originX); block[1] = (float)pose[1]; block[2] = (float)(pose[2] - originZ);
        double yaw = Math.toRadians(pose[3]), pitch = Math.toRadians(pose[4]);
        double fx = -Math.sin(yaw) * Math.cos(pitch), fy = -Math.sin(pitch), fz = Math.cos(yaw) * Math.cos(pitch);
        double rx = -Math.cos(yaw), rz = -Math.sin(yaw);                  // right = forward x up
        double ux = fy * rz - fz * 0, uy = fz * rx - fx * rz, uz = fx * 0 - fy * rx;
        block[3] = (float)fx; block[4] = (float)fy; block[5] = (float)fz;
        block[6] = (float)rx; block[7] = 0f; block[8] = (float)rz;
        block[9] = (float)ux; block[10] = (float)uy; block[11] = (float)uz;
        block[12] = (float)Math.tan(Math.toRadians(pose[5]) * .5);
    }

    // ---- offline rendering of a recording (queue worker thread)
    static void render(RenderQueue.Job job, BooleanSupplier stop) throws IOException {
        Path dir = job.scene;                          // a recording directory
        SceneSnapshot base = SceneSnapshot.load(dir.resolve("base.sgscene"));
        List<Frame> frames = readFrames(dir);
        List<Keyframe> track = readTrack(dir);
        OfflineSettings s = job.settings;
        int w = s.width > 0 ? s.width : base.width, h = s.height > 0 ? s.height : base.height;
        base.upload();
        float duration = !track.isEmpty() ? track.get(track.size() - 1).time() : frames.isEmpty() ? 0 : frames.get(frames.size() - 1).time();
        int count = Math.max(1, (int)Math.floor(duration * s.fps) + 1);
        float[] previous = null;
        float[] previousDenoised = null;
        RenderQueue.Accumulation last = null;
        int applied = 0;
        Path out = job.output();
        Files.createDirectories(out);
        for (int f = 0; f < count && !stop.getAsBoolean(); ++f) {
            float time = f / (float)s.fps;
            // Replay the recorded scene state up to this time (section changes are persistent).
            Frame state = null;
            while (applied < frames.size() && frames.get(applied).time() <= time + 1e-4f) {
                state = frames.get(applied++);
                for (SceneSnapshot.Section c : state.changed()) NativeBridge.offlineSection(c.x(), c.y(), c.z(), c.quads(), c.count());
            }
            Frame cameraFrame = state != null ? state : (applied > 0 ? frames.get(applied - 1) : null);
            float[] camera = (cameraFrame != null ? cameraFrame.camera() : base.camera).clone();
            double ox = cameraFrame != null ? cameraFrame.originX() : base.originX, oz = cameraFrame != null ? cameraFrame.originZ() : base.originZ;
            if (!track.isEmpty()) applyPose(camera, evaluate(track, time), ox, oz);
            camera[13] = (float)w / h;
            NativeBridge.offlineOrigin(ox, oz);
            // camera medium: the frame's under-water flag, with the recording's water tint when it has one
            boolean baseWater = (base.cameraMedium & 255) == 3, water = camera[19] > .5f;
            int medium = water ? (baseWater ? base.cameraMedium : 3) : (baseWater ? 0 : base.cameraMedium);
            NativeBridge.offlineBegin(w, h, s.toNative(medium), camera, previous, true);
            RenderQueue.Accumulation acc = RenderQueue.progressive(job, w, h, s);
            last = acc;
            String name = String.format("frame-%05d", f);
            ExrWriter.write(out.resolve(name + ".exr"), w, h, acc.beauty());
            float[] shown = acc.beauty();
            if (s.denoiser == OfflineSettings.Denoiser.OPTIX_TEMPORAL) {
                shown = NativeDenoise.temporal(w, h, acc.beauty(), acc.albedo(), acc.normal(), acc.motion(), previousDenoised, f == 0);
                previousDenoised = shown;
            } else if (s.denoiser == OfflineSettings.Denoiser.OIDN) {
                shown = RenderQueue.denoise(w, h, acc.beauty(), acc.albedo(), acc.normal());
            }
            if (s.png) RenderQueue.writePng(out.resolve(name + ".png"), w, h, shown, cameraFrame != null ? cameraFrame.exposure() : base.exposure);
            previous = camera;
            job.progress = (f + 1) / (double)count;
        }
        // effective parameters (of the last frame) plus the sequence; raw frames are the reference, PNGs are denoised
        String manifest = last != null ? RenderQueue.manifest(base, last, w, h, s).replaceAll("(?m)^raw=.*\\R", "")
                                       : "estimator=" + s.estimator() + "\n";
        Files.writeString(out.resolve("render.txt"), manifest + String.format(java.util.Locale.ROOT,
                "frames=%d%nfps=%d%nframes_raw=frame-NNNNN.exr%nframes_shown=frame-NNNNN.png (%s)%n", count, s.fps, s.denoiser));
    }
}
