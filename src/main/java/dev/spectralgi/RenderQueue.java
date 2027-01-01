package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.SpectralIntegrator;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.Reader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import javax.imageio.ImageIO;

/**
 * Offline render queue. Jobs live in spectralgi/queue/<id>.job (properties: type, scene file, settings,
 * status); outputs go to spectralgi/renders/<id>/. A single worker thread renders pending jobs one after the
 * other on the native offline instance (it does not share the real-time renderer's lock), in tiles so no GPU
 * launch runs long. Usable from the title screen: a job only needs its scene snapshot file.
 */
public final class RenderQueue {
    static final Path ROOT = Path.of("spectralgi"), QUEUE = ROOT.resolve("queue"), RENDERS = ROOT.resolve("renders");

    public static final class Job {
        public String id, type = "photo";
        public volatile String status = "pending", message = "";
        public Path scene;
        public OfflineSettings settings = OfflineSettings.photo();
        public volatile double progress;
        public volatile boolean progressEstimated;  // progress from the error's convergence (no sample / time budget)
        public volatile int samples;
        public volatile double noise = -1;          // last relative standard error of the image mean
        public volatile double relMse = -1, mape = -1, rmse = -1, seconds = -1;   // estimated errors (metrics)
        public volatile Preview preview;            // live image of a running photo job (worker thread)
        public int order;                           // queue position (lower renders first)
        private float[] previewCamera;
        private Path previewFile;

        void retirePreview() {
            if (previewFile == null) return;
            try { Files.deleteIfExists(previewFile); }
            catch (IOException e) { System.out.println("[SpectralGI] preview retained: " + e); }
            previewFile = null;
        }
        boolean headless; // CLI has no queue screen. Still report at log and stop boundaries.
        volatile float exposure = 1;                // the snapshot's exposure (preview display curve)
        public Path output() { return RENDERS.resolve(id); }

        private int frame, range = 1, stratum, strata = 1;
        void frame(int index, int first, int end) {
            frame = index - first;
            range = end - first;
            stratum = 0;
            strata = 1;
            progress = frame / (double)range;
            progressEstimated = false;
        }
        void stratum(int index, int count) {
            stratum = index;
            strata = count;
            advance(0,false);
        }
        void report(Metrics m) {
            noise = m == null ? -1 : m.noise();
            relMse = m == null ? -1 : m.relMse();
            mape = m == null ? -1 : m.mape();
            rmse = m == null ? -1 : m.rmse();
        }
        void advance(double fraction, boolean estimated) {
            progress = (frame + (stratum + fraction)/strata) / range;
            progressEstimated = estimated;
        }
    }
    /** Tone-mapped live image (ABGR, top row first) and its version (screens re-upload when it changes). */
    record Preview(int w, int h, int[] abgr, long version) {}
    /**
     * Error estimates of the current image, all from the estimator's own per-pixel variance of the mean V (sums
     * of n estimates and their squares): no reference image is needed, and for unbiased estimators they estimate
     * the expected error against the exact image (consistent ones: variance only, the merging bias is not in V).
     *  noise:  max(p95, p99.5 / 4) of sqrt(V) / max(|mean|, floor)  (the stop criterion so far)
     *  relMSE: mean of V / (mean^2 + floor^2)
     *  MAPE:   mean of sqrt(2/pi) sqrt(V) / max(|mean|, floor)  (expected |error| of a Gaussian mean)
     *  RMSE:   sqrt(mean V) / image average  (relative to the image's average luminance)
     * floor = 2% of the image's average luminance. V per pixel: sum_c Y_c Var_c (luminance weights, so colour noise
     * counts as well).
     */
    public record Metrics(double noise, double relMse, double mape, double rmse) {
        double of(OfflineSettings.Metric m) {
            return switch (m) { case NOISE -> noise; case RELMSE -> relMse; case MAPE -> mape; case RMSE -> rmse; };
        }
        /** Estimated fraction of the work done to reach `threshold`: errors fall as 1/sqrt(n) (relMSE as 1/n). */
        double progress(OfflineSettings.Metric m, double threshold) {
            double v = of(m);
            if (!(v > 0) || !(threshold > 0)) return 0;
            double f = m == OfflineSettings.Metric.RELMSE ? threshold / v : (threshold / v) * (threshold / v);
            return Math.min(1, f);
        }
    }

    private static final List<Job> jobs = new ArrayList<>();
    private static long previewVersion;
    private static volatile Thread worker;
    private static volatile boolean stopRequested;

    static synchronized List<Job> jobs() {
        if (jobs.isEmpty()) load();
        return new ArrayList<>(jobs);
    }

    static synchronized boolean running() { return worker != null && worker.isAlive(); }

    static synchronized void add(Job job) {
        if (jobs.isEmpty()) load();
        job.order = jobs.stream().mapToInt(j -> j.order + 1).max().orElse(0);
        jobs.add(job);
        save(job);
    }

    /** Moves a job up (delta < 0) or down in the queue; the worker always takes the first pending job. */
    static synchronized void move(Job job, int delta) {
        int i = jobs.indexOf(job), k = Math.clamp(i + delta, 0, jobs.size() - 1);
        if (i < 0 || k == i) return;
        jobs.remove(i);
        jobs.add(k, job);
        for (int n = 0; n < jobs.size(); ++n) if (jobs.get(n).order != n) { jobs.get(n).order = n; save(jobs.get(n)); }
    }

    // ---- export / import: one zip (.sgjob) holding the job file and its scene (snapshot file or recording folder)
    static final Path EXPORTS = ROOT.resolve("exports"), IMPORTED = ROOT.resolve("imported");

    static void exportJob(Job job, Path target) throws IOException {
        JobArchive.write(job,target);
    }

    /** Import a new pending job. Never replace an existing scene or its result. */
    static synchronized Job importJob(Path source) throws IOException {
        if (jobs.isEmpty()) load();
        try (var archive = JobArchive.open(source,IMPORTED)) {
            Properties p = archive.properties;
            String base = safeId(p.getProperty("id","imported"));
            String id = base;
            for (int n=2; Files.exists(QUEUE.resolve(id + ".job")) || jobExists(id) || Files.exists(RENDERS.resolve(id))
                    || Files.exists(IMPORTED.resolve(id)) || Files.exists(IMPORTED.resolve(id + ".sgscene")); ++n)
                id = base + "-" + n;
            Job job = new Job();
            job.id = id;
            job.type = archive.type;
            job.settings = OfflineSettings.load(p);
            job.scene = archive.install(IMPORTED,id);
            add(job);
            return job;
        }
    }
    private static boolean jobExists(String id) { return jobs.stream().anyMatch(j -> j.id.equals(id)); }
    /** A file-name-safe job id (letters, digits, '-', '_'; never empty, never a path). */
    static String safeId(String raw) {
        String s = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9_-]", "_");
        return s.isEmpty() || s.chars().allMatch(c -> c == '_') ? "imported" : s;
    }
    /** base, or base-2, base-3, ... when a job or an output folder of that id exists already (ids made from the clock
     *  collided when two photos were taken within one second). */
    static synchronized String uniqueId(String base) {
        if (jobs.isEmpty()) load();
        String id = base;
        for (int n = 2; Files.exists(QUEUE.resolve(id + ".job")) || Files.exists(RENDERS.resolve(id)) || jobExists(id); ++n) id = base + "-" + n;
        return id;
    }

    static synchronized void remove(Job job) {
        jobs.remove(job);
        try { Files.deleteIfExists(QUEUE.resolve(job.id + ".job")); } catch (IOException ignored) {}
    }

    /** Queues a job again (after its settings changed); the previous outputs are kept under <id>-<time>. */
    static synchronized void rerender(Job job) {
        if (job.status.equals("rendering")) return;
        try {
            if (Files.isDirectory(job.output())) {
                String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
                Files.move(job.output(), RENDERS.resolve(uniqueId(job.id + "-" + stamp)));
            }
        } catch (IOException e) {
            job.message = String.valueOf(e.getMessage());
            SpectralClient.LOG.warn("Could not keep the previous outputs of {}", job.id, e);
            return;  // Never render over the only copy of a previous result.
        }
        job.status = "pending"; job.message = ""; job.progress = 0; job.samples = 0; job.noise = -1;
        job.relMse = job.mape = job.rmse = job.seconds = -1; job.preview = null; job.progressEstimated = false;
        save(job);
    }

    /** A new pending job with the same scene and a copy of the settings (for parameter variants). */
    static synchronized Job duplicate(Job job) {
        if (jobs.isEmpty()) load();
        Job copy = new Job();
        int n = 2;
        String base = job.id.replaceAll("-v\\d+$", "");
        while (true) {
            String id = base + "-v" + n;
            boolean used = Files.exists(QUEUE.resolve(id + ".job")) || Files.exists(RENDERS.resolve(id)) || jobExists(id);
            if (!used) { copy.id = id; break; }
            ++n;
        }
        copy.type = job.type; copy.scene = job.scene; copy.settings = job.settings.copy();
        copy.order = jobs.stream().mapToInt(j -> j.order + 1).max().orElse(0);
        jobs.add(copy);
        save(copy);
        return copy;
    }

    private static boolean qaStarted;
    /** QA (-Dspectralgi.qaTitleQueue=true, launched with -Menu): render the queue from a cold title screen, then quit. */
    public static synchronized void qaColdStart() {
        if (qaStarted) return;
        qaStarted = true;
        start();
        Thread watch = new Thread(() -> {
            long until = System.currentTimeMillis() + 240_000;
            while (System.currentTimeMillis() < until) {
                try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                boolean busy = jobs().stream().anyMatch(j -> j.status.equals("pending") || j.status.equals("rendering"));
                if (!busy && !running()) break;
            }
            StringBuilder b = new StringBuilder();
            for (Job j : jobs()) b.append(j.id).append(' ').append(j.status).append(' ').append(j.samples).append(' ').append(j.message).append('\n');
            SpectralClient.LOG.info("QA title queue:\n{}", b);
            var client = net.minecraft.client.MinecraftClient.getInstance();
            client.execute(client::scheduleStop);
        }, "SpectralGI QA title queue");
        watch.setDaemon(true);
        watch.start();
    }

    static synchronized void start() {
        if (running()) return;
        if (jobs.isEmpty()) load();          // a cold start (title screen, nothing listed yet) must see the saved queue
        stopRequested = false;
        worker = new Thread(RenderQueue::work, "SpectralGI render queue");
        worker.setDaemon(true);
        worker.start();
    }

    static void stop() { stopRequested = true; }

    private static void work() {
        try {
            NativeBridge.loadOffline();              // also from a cold title screen (no world has loaded the renderer)
        } catch (RuntimeException | LinkageError e) {
            SpectralClient.LOG.warn("Offline renderer unavailable", e);
            return;
        }
        while (!stopRequested) {
            Job next = null;
            synchronized (RenderQueue.class) {
                for (Job j : jobs) if (j.status.equals("pending")) {
                    next = j;
                    j.status = "rendering";
                    j.message = "";
                    break;
                }
            }
            if (next == null) break;
            try {
                save(next);
                if (next.type.equals("cinema")) Cinema.render(next, () -> stopRequested);
                else renderPhoto(next, () -> stopRequested);
                if (!stopRequested && next.type.equals("photo") && next.settings.png)
                    next.preview = null;  // Release the noisy live image before publishing the finished PNG.
                next.status = stopRequested ? "pending" : "done";
            } catch (Throwable e) {
                next.status = "failed"; next.message = String.valueOf(e.getMessage());
                SpectralClient.LOG.warn("Render job {} failed", next.id, e);
            }
            save(next);
        }
    }

    /**
     * Render a recording from a standalone JVM. The caller owns the offline renderer
     * between NativeBridge.loadOffline() and offlineClose(), just as for renderPhoto.
     * Job.scene is a recording directory. The callback can run before each pass
     * or tile. The first true result cancels the take, discarding a partial frame.
     */
    public static void renderCinema(Job job, BooleanSupplier stop) throws IOException {
        if (!"cinema".equals(job.type) || job.id == null || !job.id.equals(safeId(job.id)))
            throw new IllegalArgumentException("Expected a cinema job with a file-safe ID");
        CinemaPlan plan = CinemaPlan.defaults(job.settings);
        CinemaIndex.reserve(job.output(), plan.resume());
        Cinema.render(job, stop, SceneEdits.CameraEdit.IDENTITY, plan);
    }

    /** Renders one still: progressive passes until the sample budget, time limit or noise threshold. */
    public static void renderPhoto(Job job) throws IOException {
        renderPhoto(job, () -> false);
    }

    /**
     * Render a still with a caller-owned pause signal. The first true result
     * stops the job at a pass boundary. Resumable integrators keep a checkpoint
     * after a completed image pass. A pause before the first pass writes no
     * empty image. Independent renders ignore the in-game queue's stop flag.
     */
    public static void renderPhoto(Job job, BooleanSupplier pause) throws IOException {
        java.util.Objects.requireNonNull(pause);
        if (pause.getAsBoolean()) return;
        renderPhoto(job, SceneSnapshot.load(job.scene), null, pause);
    }

    /** The caller owns the scene and may apply a headless pack override before rendering. */
    static void renderPhoto(Job job, SceneSnapshot scene, RenderCheckpoint.Request batch) throws IOException {
        renderPhoto(job, scene, batch, () -> false);
    }

    static void renderPhoto(Job job, SceneSnapshot scene, RenderCheckpoint.Request batch,
                            BooleanSupplier pause) throws IOException {
        OfflineSettings s = job.settings.copy();            // what this run uses, whatever an open editor does
        int w = s.width > 0 ? s.width : scene.width, h = s.height > 0 ? s.height : scene.height;
        scene.camera[13] = (float)w / h;
        job.exposure = scene.exposure;
        if (s.external()) IntegratorProviders.validate(s);
        var cp = RenderCheckpoint.start(s, w, h, scene.filmKey());
        if (batch != null) {
            if ((batch.keep() || batch.from() != null) && !resumable(s))
                throw new IOException("This integrator cannot continue from a film: " + s.integrator);
            cp.keep = batch.keep();
            if (batch.from() != null) {
                cp.read(batch.from(), w, h);
                if (s.samples > 0 && cp.pass > s.samples)
                    throw new IOException("The checkpoint already has " + cp.pass + " samples. Increase --samples.");
            }
            // Branching a film never replaces its source. Reserve a new directory after validation.
            Files.createDirectories(job.output().getParent());
            Files.createDirectory(job.output());
        } else if (resumable(s)) cp.restore(job, w, h);
        FilmPost post = FilmPost.select(s);
        if (s.external()) {
            try (RayScene rays = RayScene.open(scene, s.rayOptions(), s.lens)) {
                job.previewCamera = rays.camera();
                Accumulation acc = integrate(job, s, cp, rays,
                        new SpectralIntegrator.Frame(w, h, s.seed, s.filterRadius, s.lens), pause);
                if (acc == null) return;
                FilmOutput.writePhoto(job, scene, job.previewCamera, rays.cameraMedium(), acc, w, h, s, rays, post, cp.keep);
                cp.published(job);
            }
            return;
        }
        scene.uploadOffline();
        NativeBridge.offlineWarmAdaptive(0);                // a photo always starts cold (a cinema job may have stopped mid-way)
        NativeBridge.offlineBegin(w, h, s.withBudget(s.toNative(scene.cameraMedium)), scene.camera, null, true);
        int medium = NativeBridge.frameMedium(true);
        job.previewCamera = scene.camera.clone();
        job.previewCamera[19] = (medium & 255) == 3 ? 1 : 0;
        if (cp.sum != null) {
            NativeBridge.offlineResumeFilm(cp.sum, cp.sq, cp.alb, cp.nor, cp.motion, cp.gpuPasses, cp.iteration);
            System.out.printf(java.util.Locale.ROOT, "[SpectralGI] render %s: resumed at %d samples, %.0f s%n", job.id, cp.pass, cp.seconds);
        }
        Accumulation acc = progressive(job, w, h, s, cp, pause);
        if (acc == null) return;
        FilmOutput.writePhoto(job, scene, job.previewCamera, medium, acc, w, h, s, null, post, cp.keep);
        cp.published(job);
    }

    /** Pause / resume: every estimator whose state is its per-pixel sums and an iteration index (not SPPM, PSSMLT). */
    static boolean resumable(OfflineSettings s) {
        return s.external() || s.adaptive || s.integrator != OfflineSettings.Integrator.SPPM && s.integrator != OfflineSettings.Integrator.MLT;
    }

    /** samples: GPU passes (PT: samples per pixel; bidirectional: iterations); cpuPasses: CPU iterations or passes. */
    record Accumulation(float[] beauty, float[] albedo, float[] normal, float[] motion, int samples,
                        boolean gpu, boolean cpu, int cpuPasses, double seconds, double noise, FilmStatistics statistics) {}

    static Accumulation integrate(Job job, OfflineSettings s, RenderCheckpoint cp, RayScene rays,
                                  SpectralIntegrator.Frame frame, BooleanSupplier stop) throws IOException {
        try (IntegratorFilm film = new IntegratorFilm(rays, s, cp, frame)) {
            long start = System.nanoTime() - (long)(cp.seconds * 1e9);
            return progressiveLoop(job, frame.width(), frame.height(), s, start, 0, true, false, false, cp, film, stop);
        }
    }

    static Accumulation progressive(Job job, int w, int h, OfflineSettings s, BooleanSupplier stop) throws IOException {
        return progressive(job, w, h, s, RenderCheckpoint.start(s, w, h, "cinema"), stop);
    }

    private static Accumulation progressive(Job job, int w, int h, OfflineSettings s, RenderCheckpoint cp,
                                             BooleanSupplier stop) throws IOException {
        long start = System.nanoTime() - (long)(cp.seconds * 1e9);
        int tile = 512;
        // Resume has copied the sums onto the GPU. Reuse the host buffers for further snapshots.
        if (cp.sum == null) { cp.sum = direct(w, h); cp.sq = direct(w, h); }
        // Count the primary device toward the stopping budget. Merge actual sample counts per pixel,
        // including any auxiliary CPU samples from previous runs with a different device selection.
        final boolean bidirectional = s.adaptive || s.integrator != OfflineSettings.Integrator.PATH && s.integrator != OfflineSettings.Integrator.BRANCHED;
        final boolean gpu = s.devices != OfflineSettings.Devices.CPU;
        final boolean cpu = s.devices != OfflineSettings.Devices.GPU;
        if (!gpu && cp.motion == null) NativeBridge.offlineAov(); // Never add the same guide samples twice.
        final boolean complete = s.samples > 0 && cp.pass >= s.samples;
        if (cpu && !complete) {
            int remaining = !gpu && s.samples > 0 ? s.samples - cp.pass : 0;
            NativeBridge.offlineCpuSchedule(cp.cpuSeed, remaining);
            NativeBridge.offlineCpuStart(Math.max(1, Runtime.getRuntime().availableProcessors() - 2));
        }
        try {
            return progressiveLoop(job, w, h, s, start, tile, gpu, cpu && !complete, bidirectional, cp, null, stop);
        } finally {
            if (cpu) NativeBridge.offlineCpuStop();          // also when a launch or read throws (idempotent)
        }
    }

    private static Accumulation progressiveLoop(Job job, int w, int h, OfflineSettings s, long start,
                                                int tile, boolean gpu, boolean cpu, boolean bidirectional, RenderCheckpoint cp,
                                                IntegratorFilm film, BooleanSupplier stop) throws IOException {
        // Pause a photo only at a full-pass boundary so the next pass index is
        // valid on resume. A movie can discard its partial frame immediately.
        boolean photo = job.type.equals("photo");
        BooleanSupplier abortTile = photo ? () -> false : stop;
        ByteBuffer sum = cp.sum, sq = cp.sq;
        int pass = cp.pass;
        job.samples = pass;
        long lastCheck = start, lastLog = start, lastSave = System.nanoTime();
        boolean paused = false, firstProgress = photo && job.headless && s.samples >= 16;
        boolean proof = photo && job.headless && s.png && Boolean.getBoolean("spectralgi.stillPreview");
        while (s.samples <= 0 || pass < s.samples) {
            if (stop.getAsBoolean()) {
                paused = true;
                break;
            }
            if (film != null) {
                if (!film.pass(pass, abortTile)) return null;
            }
            else if (gpu && bidirectional) NativeBridge.offlineRender(1, 0, 0, w, h);      // one iteration (tiled natively)
            else if (gpu) {
                for (int ty = 0; ty < h; ty += tile) for (int tx = 0; tx < w; tx += tile) {
                    if (abortTile.getAsBoolean()) return null;
                    NativeBridge.offlineRender(1, tx, ty, Math.min(tile, w - tx), Math.min(tile, h - ty));
                }
            } else {
                try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            ++pass;
            if (gpu && bidirectional) {
                // Zero is meaningful during Adaptive warm-up, even for a one-iteration photo.
                pass = cp.pass + (NativeBridge.offlinePasses() - cp.gpuPasses);
                if (!s.adaptive) pass = Math.max(1, pass);  // MLT: mutations per pixel
            }
            if (cpu && !gpu) pass = cp.pass + (NativeBridge.offlineCpuPasses() - cp.cpuSeed);
            job.samples = pass;
            double seconds = (System.nanoTime() - start) * 1e-9;
            boolean done = s.samples > 0 && pass >= s.samples;
            // a time limit stops only once the image has samples: Adaptive's measuring iterations (20 at a cold start or
            // a cinema frame that decides again) never enter the image, and a short cinema frame (1 s per frame previews)
            // used to end inside them as a black frame (also the next frames: the warm start needs finished decisions)
            if (s.timeLimit > 0 && seconds >= s.timeLimit) {
                if (pass > 0) done = true;
                else if (seconds >= 10.0 * s.timeLimit + 60)
                    throw new IllegalStateException("Timed out before the first image iteration");
            }
            job.seconds = seconds;
            // Read the full film every two seconds for interactive display
            // or an error-based stop. A fixed-budget CLI job only needs
            // intermediate metrics when printing progress. The final
            // readback and checkpoint schedule are independent of both.
            long now = System.nanoTime();
            boolean logDue = now - lastLog > 30_000_000_000L;
            if (firstProgress && pass > cp.pass) {
                firstProgress = false;
                if (!logDue && !done)
                    System.out.printf(java.util.Locale.ROOT, "[SpectralGI] render %s: %d samples, %.2f s, tracing%n",
                            job.id, pass, seconds);
            }
            boolean monitor = !job.headless || s.noiseThreshold > 0;
            Metrics metrics = null;
            if (pass >= 2 && (monitor ? now - lastCheck >= 2_000_000_000L : logDue && !done)) {
                lastCheck = System.nanoTime();
                if (film == null) NativeBridge.offlineRead(sum, sq, null, null, null);
                if (cpu) NativeBridge.offlineCpuRead(sum, sq, null, null);
                var estimates = FilmStatistics.measure(sum.asFloatBuffer(), sq.asFloatBuffer(), w * h);
                metrics = estimates.metrics();
                job.report(metrics);
                if (photo && !job.headless) job.preview = FilmPreview.from(
                        sum.asFloatBuffer(), w, h, job.exposure, s.look, job.previewCamera).screen(++previewVersion);
                if (proof && logDue && !done) {
                    // Use the existing progress readback. A busy preview file
                    // must never interrupt a long render or its checkpoint.
                    try {
                        job.previewFile = FilmPreview.from(sum.asFloatBuffer(), w, h, job.exposure,
                                s.look, job.previewCamera).publish(job.output());
                    } catch (IOException | RuntimeException ex) {
                        System.out.println("[SpectralGI] render " + job.id + ": preview disabled: " + ex);
                        proof = false;
                    }
                }
                if (estimates.reached(pass, s)) done = true;
            }
            // every 5 minutes a checkpoint as well (a crash or a closed game resumes from it, see Checkpoint)
            if (resumable(s) && photo && System.nanoTime() - lastSave > 300_000_000_000L) {
                lastSave = System.nanoTime();
                if (film != null) cp.saveExtension(job, w, h, pass, seconds);
                else {
                    cp.snapshot(w, h, cpu, false);
                    cp.save(job, w, h, gpu, cpu, (System.nanoTime() - start) * 1e-9);
                }
            }
            // progress in the game log every 30 s (stdout: no game classes here, the queue also runs headless)
            if (logDue && !(job.headless && done)) {
                lastLog = System.nanoTime();
                System.out.printf(java.util.Locale.ROOT, "[SpectralGI] render %s: %d samples, %.0f s, noise %.4f relMSE %.3g MAPE %.4f RMSE %.4f%s%n",
                        job.id, pass, seconds, job.noise, job.relMse, job.mape, job.rmse, film == null && s.adaptive ? " | " + NativeBridge.offlineAdaptive() : "");
            }
            // progress: the larger of the budgets' fractions; with only an error threshold, its estimated fraction
            double budget = Math.max(s.samples > 0 ? Math.min(1, pass / (double)s.samples) : 0, s.timeLimit > 0 ? Math.min(1, seconds / s.timeLimit) : 0);
            if (s.samples == 0 && s.timeLimit == 0 && s.noiseThreshold > 0) {
                if (metrics != null) job.advance(Math.min(.999, metrics.progress(s.stopMetric, s.noiseThreshold)), true);
            } else job.advance(budget, false);
            if (done) break;
        }
        // A callback may report an edge only once. Remember it through
        // final readback instead of consulting the callback again to save.
        paused = paused || stop.getAsBoolean();
        if (paused && (!photo || pass == 0)) return null;
        if (film == null) cp.snapshot(w, h, cpu, true);
        int cpuCount = cp.cpuPasses + (cpu ? NativeBridge.offlineCpuSnapshotPasses() : 0);
        int gpuCount = film != null ? pass : gpu ? NativeBridge.offlinePasses() : cp.gpuPasses;
        if (cpu && !gpu) job.samples = cp.pass + (cpuCount - cp.cpuPasses);
        FilmStatistics last = FilmStatistics.measure(sum.asFloatBuffer(), sq.asFloatBuffer(), w * h);
        job.report(last.metrics());
        job.seconds = (System.nanoTime() - start) * 1e-9;
        if (photo && !job.headless) job.preview = FilmPreview.from(
                sum.asFloatBuffer(), w, h, job.exposure, s.look, job.previewCamera).screen(++previewVersion);
        // paused: keep the state for a later resume (the outputs below are still written: the image so far)
        if (photo && (paused || cp.keep) && resumable(s)) {
            // A failed scheduled save can wait for the next interval.
            // A user-requested pause must leave a usable continuation.
            if (paused) cp.keep = true;
            if (film != null) cp.saveExtension(job, w, h, pass, job.seconds);
            else cp.save(job, w, h, gpu, cpu, job.seconds);
        }
        return new Accumulation(mean(sum.asFloatBuffer(), w * h), mean(cp.alb.asFloatBuffer(), w * h),
                                mean(cp.nor.asFloatBuffer(), w * h), raw(cp.motion.asFloatBuffer(), w * h), gpuCount,
                                gpuCount > 0, cpuCount > 0, cpuCount, (System.nanoTime() - start) * 1e-9, job.noise, last);
    }

    /**
     * Noise of the image from per-pixel sums (r, g, b, count) and per-channel second moments (r^2, g^2, b^2, n) of n
     * independent estimates (SPPM / MLT publish equivalent moments). Per pixel: the standard error of the mean of
     * every channel, combined as sqrt(sum_c Y_c Var_c) with the luminance weights Y_c (not their squares), so noise
     * that keeps the luminance constant but changes the colour is measured too, relative to the pixel's luminance
     * (floor: 2% of the image's average, so black areas do not hold the render forever). The image value is the
     * larger of the 95th percentile and a quarter of the 99.5th percentile, so a small region that stays very noisy
     * (a caustic, a patch of water) still holds the render. For consistent estimators (VCM, PPM, SPPM) this
     * measures the variance, not the merging bias.
     */
    static double relativeError(FloatBuffer sum, FloatBuffer sq, int pixels) { return metrics(sum, sq, pixels).noise(); }

    /**
     * Estimates error from the first two raw RGBA film buffers of {@link NativeBridge#offlineRead}.
     * Buffers start at index zero. The fourth component of the sum is the per-pixel sample count.
     * Reads without changing either buffer's position. Returns four ones if unavailable.
     * Use {@link FilmStatistics#measure} to test coverage before applying a threshold.
     */
    public static Metrics metrics(FloatBuffer sum, FloatBuffer sq, int pixels) {
        return FilmStatistics.measure(sum, sq, pixels).orDefault();
    }

    static int display(double value, float exposure) {
        float v = (float)Math.max(0, value) * exposure;
        if (!Float.isFinite(v)) v = 0;
        float film = Math.min(1, Math.max(0, (v * (2.51f * v + .03f)) / (v * (2.43f * v + .59f) + .14f)));
        float g = film <= .0031308f ? 12.92f * film : (float)(1.055 * Math.pow(film, 1 / 2.4) - .055);
        return Math.round(Math.min(1, Math.max(0, g)) * 255);
    }

    static ByteBuffer direct(int w, int h) {
        return ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(w, h), 16)).order(ByteOrder.nativeOrder());
    }

    static float[] mean(FloatBuffer b, int pixels) {
        float[] out = new float[3 * pixels];
        for (int i = 0; i < pixels; ++i) {
            float n = Math.max(1f, b.get(4 * i + 3));
            for (int c = 0; c < 3; ++c) out[3 * i + c] = b.get(4 * i + c) / n;
        }
        return out;
    }

    static float[] raw(FloatBuffer b, int pixels) { float[] out = new float[4 * pixels]; b.get(out); return out; }

    static float[] denoise(int w, int h, float[] color, float[] albedo, float[] normal) {
        return denoise(w, h, color, albedo, normal, null);
    }

    static float[] denoise(int w, int h, float[] color, float[] albedo, float[] normal, float[] camera) {
        return denoise(w, h, color, albedo, normal, camera, null);
    }

    static float[] denoise(int w, int h, float[] color, float[] albedo, float[] normal, float[] camera, StarGuide stars) {
        ByteBuffer c = floats(color), a = floats(albedo), n = floats(normal), o = ByteBuffer.allocateDirect(color.length * 4).order(ByteOrder.nativeOrder());
        boolean customSensor = FilmSpace.spectral(camera) == FilmSpace.SENSOR;
        StarGuide.Footprint layer = stars == null || customSensor ? null : stars.project(albedo, normal);
        if (layer != null) layer.remove(c.asFloatBuffer());
        NativeBridge.denoiseSpectralOidn(w, h, c, a, n, o, customSensor);
        float[] out = new float[color.length]; o.asFloatBuffer().get(out);
        if (layer != null) layer.restore(out);
        return out;
    }

    static ByteBuffer floats(float[] v) {
        ByteBuffer b = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder());
        b.asFloatBuffer().put(v);
        return b;
    }

    /** Only the client installs a selector. Standalone renders have no GL context. */
    static volatile FilmPost.Selector postHook;

    /** The third channel of the motion AOV. A depth-aware pack also needs a valid
     * far plane when a camera pans completely off the ground into open sky. */
    static float[] depthOf(Accumulation acc, int w, int h, boolean includeSky) {
        float[] m = acc.motion();
        if (m == null || m.length < 4 * w * h) return null;
        float[] d = new float[w * h];
        boolean any = false;
        for (int i = 0; i < w * h; ++i) { d[i] = Math.max(0, m[4 * i + 2]); any |= d[i] > 0; }
        return any || includeSky ? d : null;
    }

    /** Display-relative linear image (1 = display white, renderer row order) for PNG outputs and the shader pack, at the
     *  capture's exposure; look: with the light look of the real-time display (bloom, night look; Look). */
    static float[] displayLinear(float[] rgb, int w, int h, float exposure, boolean look, float[] camera) {
        return displayLinear(rgb, w, h, exposure, look, camera, null);
    }

    static float[] displayLinear(float[] rgb, int w, int h, float exposure, boolean look, float[] camera, float[] water) {
        return displayLinear(rgb, w, h, exposure, look, camera, water, null);
    }

    static float[] displayLinear(float[] rgb, int w, int h, float exposure, boolean look, float[] camera, float[] water,
                                 byte[] surfaces) {
        return displayLinear(rgb,w,h,exposure,look,camera,water,surfaces,0);
    }

    static float[] displayLinear(float[] rgb, int w, int h, float exposure, boolean look, float[] camera, float[] water,
                                 byte[] surfaces,float spread) {
        if (look || Environment.hasPerceptualDisplay(camera)) {
            float[] developed = Look.image(rgb, w, h, exposure, camera, look, water, surfaces,spread);
            if (developed != null) return developed;
        }
        float[] out = new float[3 * w * h];
        boolean post = camera != null && camera.length > Environment.FLOATS
                && GraphicsProgram.embedded(camera).stages().contains(GraphicsProgram.Stage.POST);
        for (int i = 0; i < out.length; ++i)
            out[i] = Float.isFinite(rgb[i]) ? (post ? rgb[i] : Math.max(0, rgb[i])) * exposure : 0;
        if (post) NativeBridge.programPostWater(camera, out, w, h, water);
        return out;
    }
    /** The real-time display curve (filmic shoulder, sRGB) at the exposure of the capture. */
    static void writePng(Path file, int w, int h, float[] rgb, float exposure) throws IOException {
        writePng(file, encodeImage(w, h, rgb, exposure));
    }

    static void writePng(Path file, BufferedImage img) throws IOException {
        RenderIO.replace(file, false, out -> {
            if (!ImageIO.write(img, "png", out)) throw new IOException("PNG writer unavailable");
        });
    }

    static BufferedImage encodeImage(int w, int h, float[] rgb, float exposure) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            int i = 3 * ((h - 1 - y) * w + x), p = 0;
            for (int c = 0; c < 3; ++c) p = p << 8 | display(rgb[i + c], exposure);
            img.setRGB(x, y, p);
        }
        return img;
    }

    static synchronized void save(Job job) {
        try {
            Files.createDirectories(QUEUE);
            Properties p = job.settings.save();
            p.setProperty("type", job.type); p.setProperty("status", job.status); p.setProperty("message", job.message);
            p.setProperty("scene", job.scene.toString());
            p.setProperty("samplesDone", Integer.toString(job.samples));
            p.setProperty("progressDone", Double.toString(job.progress));
            if (job.noise >= 0) p.setProperty("noiseReached", Double.toString(job.noise));
            if (job.relMse >= 0) p.setProperty("relMseReached", Double.toString(job.relMse));
            if (job.mape >= 0) p.setProperty("mapeReached", Double.toString(job.mape));
            if (job.rmse >= 0) p.setProperty("rmseReached", Double.toString(job.rmse));
            if (job.seconds >= 0) p.setProperty("secondsDone", Double.toString(job.seconds));
            p.setProperty("order", Integer.toString(job.order));
            RenderIO.replace(QUEUE.resolve(job.id + ".job"), false, stream -> {
                var writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8);
                p.store(writer, "SpectralGI render job");
                writer.flush();
            });
        } catch (IOException e) {
            SpectralClient.LOG.warn("Could not save render job {}", job.id, e);
        }
    }

    private static void load() {
        if (!Files.isDirectory(QUEUE)) return;
        try (Stream<Path> files = Files.list(QUEUE)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".job")).sorted(Comparator.naturalOrder()).toList()) {
                Properties p = new Properties();
                try (Reader in = Files.newBufferedReader(f)) { p.load(in); }
                Job j = new Job();
                j.id = f.getFileName().toString().replace(".job", "");
                j.type = p.getProperty("type", "photo"); j.status = p.getProperty("status", "pending");
                if (j.status.equals("rendering")) j.status = "pending";
                j.message = p.getProperty("message", ""); j.scene = Path.of(p.getProperty("scene", ""));
                j.settings = OfflineSettings.load(p);
                try {
                    j.samples = Integer.parseInt(p.getProperty("samplesDone", "0"));
                    j.progress = Double.parseDouble(p.getProperty("progressDone", "0"));
                    j.noise = Double.parseDouble(p.getProperty("noiseReached", "-1"));
                    j.relMse = Double.parseDouble(p.getProperty("relMseReached", "-1"));
                    j.mape = Double.parseDouble(p.getProperty("mapeReached", "-1"));
                    j.rmse = Double.parseDouble(p.getProperty("rmseReached", "-1"));
                    j.seconds = Double.parseDouble(p.getProperty("secondsDone", "-1"));
                    j.order = Integer.parseInt(p.getProperty("order", Integer.toString(jobs.size())));
                } catch (NumberFormatException ignored) {}
                jobs.add(j);
            }
            jobs.sort(Comparator.comparingInt((Job j) -> j.order));       // stable: equal orders keep the file order
        } catch (IOException e) {
            SpectralClient.LOG.warn("Could not read the render queue", e);
        }
    }
}
