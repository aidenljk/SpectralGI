package dev.spectralgi;

import dev.spectralgi.api.CameraTrack;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;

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

    // ---- recording (render thread)
    private static RecordingWriter stream;
    private static long recordStart;
    static final List<SceneSnapshot.Section> pendingChanges = new ArrayList<>();
    // Entities: the base snapshot reserves ENTITY_ROWS atlas rows; textures that appear later (a skin that loads, a mob
    // that walks in) are placed there and written to textures.bin.gz with the time they appeared. The entity section is
    // a changed section in every frame in which it changed; moving to another key deletes the old one (count 0).
    static final int ENTITY_ROWS = 512;
    private static EntityAtlas entityRegion;
    private static int[] entityKey;
    private static int entityHash;

    static boolean recording() { return stream != null; }

    static void startRecording(int radius, int width, int height) throws IOException {
        if (stream != null) return;
        final String base0 = "rec-" + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        String name = base0;
        for (int n = 2; Files.exists(RECORDINGS.resolve(name)); ++n) name = base0 + "-" + n;     // two within a second
        SceneSnapshot base = SceneSnapshot.capture(radius, width, height, ENTITY_ROWS);
        stream = RecordingWriter.capture(RECORDINGS.resolve(name), base);
        entityRegion = base.entities; entityKey = null; entityHash = 0;
        for (SceneSnapshot.Section s : base.sections)
            if (FrameStream.entityKey(s.y())) { entityKey = new int[]{s.x(), s.y(), s.z()}; entityHash = hash(s.quads()); }
        recordStart = Long.MIN_VALUE;
        synchronized (pendingChanges) { pendingChanges.clear(); }
    }

    private static int hash(java.nio.ByteBuffer b) { return b == null ? 0 : b.duplicate().clear().hashCode(); }

    /** Entities of this frame into the pending changes, new textures into textures.bin.gz (render thread). */
    private static void recordEntities(float time) throws IOException {
        if (entityRegion == null) return;
        EntityCapture.Frame f = EntityCapture.capture(entityRegion);
        if (f == null) return;
        for (EntityAtlas.Patch p : entityRegion.patches)
            stream.texture(time, p.x(), p.y(), p.w(), p.h(), p.rgba());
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

    record TimedPatch(float time, EntityAtlas.Patch patch) {}
    static List<TimedPatch> readTextures(Path dir, SceneSnapshot base) throws IOException {
        List<TimedPatch> out = new ArrayList<>();
        int rows = base.atlasUvRows == 0 ? 0 : base.atlasH - base.atlasUvRows;
        long remaining = (long)rows * base.atlasW;
        float previous = 0;
        Path file = dir.resolve("textures.bin.gz");
        if (!Files.exists(file)) return out;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file), 1 << 16)))) {
            while (true) {
                float time;
                try { time = in.readFloat(); } catch (EOFException e) { break; }
                int x = in.readInt(), y = in.readInt(), w = in.readInt(), h = in.readInt();
                // New textures only consume reserved rows. Reject a patch
                // before allocating its payload or uploading any part of it.
                RecordingWriter.validateTexture(time, previous, x, y, w, h, base.atlasW, rows, remaining);
                previous = time;
                remaining -= (long)w * h;
                byte[] rgba = new byte[RenderIO.bytes(w, h, 4)]; in.readFully(rgba);
                out.add(new TimedPatch(time, new EntityAtlas.Patch(x, y, w, h, rgba)));
            }
        } catch (EOFException e) { /* recording cut short: the complete patches are kept */ }
        return out;
    }

    /** Called once per traced frame while recording: camera, environment and the sections changed since. */
    static void recordFrame(float[] camera, double originX, double originZ, float exposure) throws IOException {
        if (stream == null || camera == null) return;
        try {
            // The atlas and terrain snapshot may stall a game tick. Use
            // the first complete traced frame as the time origin, so the
            // movie never cuts from stale base entities into the take.
            long now = System.nanoTime();
            if (recordStart == Long.MIN_VALUE) recordStart = now;
            float time = (now - recordStart) * 1e-9f;
            recordEntities(time);
            List<SceneSnapshot.Section> changed;
            synchronized (pendingChanges) { changed = new ArrayList<>(pendingChanges); pendingChanges.clear(); }
            stream.frame(time, camera, originX, originZ, exposure, changed);
        } catch (IOException | RuntimeException e) {
            throw interrupted(releaseRecording(), e);
        }
    }

    private static RecordingWriter releaseRecording() {
        var writer = stream;
        stream = null;
        entityRegion = null;
        synchronized (pendingChanges) { pendingChanges.clear(); }
        return writer;
    }

    static final class InterruptedCapture extends IOException {
        final Path saved;
        InterruptedCapture(Path path, Throwable cause) {
            super("Recording interrupted. Preserved files at " + path, cause);
            saved = path;
        }
    }

    private static InterruptedCapture interrupted(RecordingWriter writer, Throwable failure) {
        return new InterruptedCapture(writer.preserve(failure),failure);
    }

    static Path stopRecording() throws IOException {
        var writer = releaseRecording();
        if (writer == null) throw new IOException("No active recording");
        try { return writer.finish(); }
        catch (IOException | RuntimeException failure) { throw interrupted(writer,failure); }
    }

    // ---- keyframe track
    static CameraTrack readTrack(Path dir) throws IOException {
        Path file = dir.resolve("track.txt");
        return Files.notExists(file) ? CameraTrack.EMPTY : CameraTrack.load(file);
    }

    static void writeTrack(Path dir, CameraTrack track) throws IOException {
        CinemaIndex.text(dir.resolve("track.txt"), track.source());
    }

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

    // ---- offline rendering of a recording (queue worker thread)
    static void render(RenderQueue.Job job, BooleanSupplier stop) throws IOException {
        var options = new java.util.HashMap<String,String>();
        if (System.getProperty("spectralgi.cinemaResume") == null) options.put("resume", "on");
        render(job, stop, SceneEdits.CameraEdit.IDENTITY, CinemaPlan.take(job.settings, options));
    }

    static void render(RenderQueue.Job job, BooleanSupplier stop, SceneEdits.CameraEdit pack,
                       CinemaPlan plan) throws IOException {
        try (var lock = CinemaIndex.lock(job.output())) {
            try { renderFrames(job, stop, pack, plan); }
            finally {
                // A cancellation or a failed encoder must leave the next photo independent.
                NativeBridge.offlineWarmAdaptive(0);
                if (RR_SCALE > 0) NativeBridge.offlineFilm(0f, 0f, false);
            }
        }
    }

    private static void renderFrames(RenderQueue.Job job, BooleanSupplier stop, SceneEdits.CameraEdit pack,
                                     CinemaPlan plan) throws IOException {
        Path dir = job.scene;                          // a recording directory
        SceneSnapshot base = SceneSnapshot.load(dir.resolve("base.sgscene"));
        base.camera = pack.apply(base.camera, base.originX, base.originZ);
        try (var playback = new ShotPlayback(dir, base, pack, plan.file(dir,"track.txt"), plan.file(dir,"weather.txt"))) {
            replay(job, stop, plan, playback);
        }
    }

    private static void replay(RenderQueue.Job job, BooleanSupplier stop, CinemaPlan plan,
                               ShotPlayback playback) throws IOException {
        Path dir = job.scene;
        SceneSnapshot base = playback.base;
        var weather = playback.weather;
        OfflineSettings s = job.settings.copy();            // what this run uses, whatever an open editor does
        plan.configure(s);
        if (s.external()) IntegratorProviders.validate(s);
        if (RR_SCALE > 0) s.filterRadius = RR_FILTER;
        FocusTrack focus = FocusTrack.load(plan.file(dir, "focus.txt"));
        if (focus.active() && !s.lens.enabled())
            throw new IOException("A focus track needs a positive f-number");
        int w = s.width > 0 ? s.width : base.width, h = s.height > 0 ? s.height : base.height;
        int count = playback.length(s.fps,focus.duration());
        int end = plan.limit(count);
        Path out = job.output();
        Files.createDirectories(out);
        Path recipe = out.resolve("weather.txt");
        if (plan.resume() && Files.exists(recipe) && !Files.readString(recipe).equals(weather.source()))
            throw new IOException("Weather track changed. Choose a fresh cinema output.");
        FilmPost post = FilmPost.select(s);
        CinemaIndex index = CinemaIndex.open(dir, out, plan, s, base, w, h, count, playback.summary, post);
        if (index.finished(plan.first(), end)) {
            job.progress = 1;
            return;
        }
        var output = new CinemaOutput(w, h, out, plan, index, post);
        if (weather.active()) CinemaIndex.text(recipe, weather.source());
        new CinemaTake(job,s,playback,plan,focus,w,h,count,output).render(index,stop);
    }
}
