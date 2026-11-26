package dev.spectralgi;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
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
        public String id, type = "photo", status = "pending", message = "";
        public Path scene;
        public OfflineSettings settings = OfflineSettings.photo();
        public volatile double progress;
        public volatile int samples;
        public volatile double noise = -1;          // last relative standard error of the image mean
        Path output() { return RENDERS.resolve(id); }
    }

    private static final List<Job> jobs = new ArrayList<>();
    private static Thread worker;
    private static volatile boolean stopRequested;

    static synchronized List<Job> jobs() {
        if (jobs.isEmpty()) load();
        return new ArrayList<>(jobs);
    }

    static synchronized boolean running() { return worker != null && worker.isAlive(); }

    static synchronized void add(Job job) {
        if (jobs.isEmpty()) load();
        jobs.add(job);
        save(job);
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
                Files.move(job.output(), RENDERS.resolve(job.id + "-" + stamp));
            }
        } catch (IOException e) {
            SpectralClient.LOG.warn("Could not keep the previous outputs of {}", job.id, e);
        }
        job.status = "pending"; job.message = ""; job.progress = 0; job.samples = 0; job.noise = -1;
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
            boolean used = Files.exists(QUEUE.resolve(id + ".job")) || jobs.stream().anyMatch(j -> j.id.equals(id));
            if (!used) { copy.id = id; break; }
            ++n;
        }
        copy.type = job.type; copy.scene = job.scene; copy.settings = job.settings.copy();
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
                for (Job j : jobs) if (j.status.equals("pending")) { next = j; break; }
            }
            if (next == null) break;
            try {
                next.status = "rendering"; save(next);
                if (next.type.equals("cinema")) Cinema.render(next, () -> stopRequested);
                else renderPhoto(next);
                next.status = stopRequested ? "pending" : "done";
            } catch (Throwable e) {
                next.status = "failed"; next.message = String.valueOf(e.getMessage());
                SpectralClient.LOG.warn("Render job {} failed", next.id, e);
            }
            save(next);
        }
    }

    /** Renders one still: progressive passes until the sample budget, time limit or noise threshold. */
    public static void renderPhoto(Job job) throws IOException {
        SceneSnapshot scene = SceneSnapshot.load(job.scene);
        OfflineSettings s = job.settings;
        int w = s.width > 0 ? s.width : scene.width, h = s.height > 0 ? s.height : scene.height;
        scene.camera[13] = (float)w / h;
        scene.upload();
        NativeBridge.offlineBegin(w, h, s.toNative(scene.cameraMedium), scene.camera, null, true);
        Accumulation acc = progressive(job, w, h, s);
        writeOutputs(job, scene, acc, w, h, s);
    }

    /** samples: GPU passes (PT: samples per pixel; bidirectional: iterations); cpuPasses: CPU iterations or passes. */
    record Accumulation(float[] beauty, float[] albedo, float[] normal, float[] motion, int samples,
                        boolean gpu, boolean cpu, int cpuPasses, double seconds, double noise) {}

    static Accumulation progressive(Job job, int w, int h, OfflineSettings s) {
        long start = System.nanoTime();
        int tile = 512, pass = 0;
        ByteBuffer sum = direct(w, h), sq = direct(w, h);
        // Heterogeneous rendering: CPU workers (Embree) run the same estimator; their sums are merged by count.
        // Path / branched path tracing run on the GPU (and CPU); BPT, VCM, PPM, SPPM and MLT run on the CPU workers.
        // With GPU + CPU and a CPU integrator, the GPU adds path-traced samples of the same image.
        // Every integrator runs on the GPU and on the CPU workers; GPU + CPU merges both by sample count.
        final boolean bidirectional = s.integrator != OfflineSettings.Integrator.PATH && s.integrator != OfflineSettings.Integrator.BRANCHED;
        final boolean gpu = s.devices != OfflineSettings.Devices.CPU;
        final boolean cpu = s.devices != OfflineSettings.Devices.GPU;
        if (!gpu) NativeBridge.offlineAov();                  // AOVs + motion for the denoisers (image stays CPU-only)
        if (cpu) NativeBridge.offlineCpuStart(Math.max(1, Runtime.getRuntime().availableProcessors() - 2));
        try {
            return progressiveLoop(job, w, h, s, sum, sq, start, tile, gpu, cpu, bidirectional);
        } finally {
            if (cpu) NativeBridge.offlineCpuStop();          // also when a launch or read throws (idempotent)
        }
    }

    private static Accumulation progressiveLoop(Job job, int w, int h, OfflineSettings s, ByteBuffer sum, ByteBuffer sq, long start,
                                                int tile, boolean gpu, boolean cpu, boolean bidirectional) {
        int pass = 0;
        long lastCheck = start;
        while (!stopRequested) {
            if (gpu && bidirectional) NativeBridge.offlineRender(1, 0, 0, w, h);      // one iteration (tiled natively)
            else if (gpu) {
                for (int ty = 0; ty < h; ty += tile) for (int tx = 0; tx < w; tx += tile)
                    NativeBridge.offlineRender(1, tx, ty, Math.min(tile, w - tx), Math.min(tile, h - ty));
            } else {
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
            ++pass;
            if (gpu && bidirectional) pass = Math.max(1, NativeBridge.offlinePasses());      // MLT: mutations per pixel
            if (cpu && !gpu) pass = Math.max(pass - 1, NativeBridge.offlineCpuPasses());
            job.samples = pass;
            double seconds = (System.nanoTime() - start) * 1e-9;
            boolean done = s.samples > 0 && pass >= s.samples;
            if (s.timeLimit > 0 && seconds >= s.timeLimit) done = true;
            // Noise threshold: GPU and CPU accumulations together (CPU integrators keep their own sums), checked
            // every 16 GPU passes or every 2 s when CPU workers are involved (their pass counter advances unevenly).
            boolean check = s.noiseThreshold > 0 && pass >= 16
                    && (cpu ? System.nanoTime() - lastCheck >= 2_000_000_000L : pass % 16 == 0);
            if (check) {
                lastCheck = System.nanoTime();
                NativeBridge.offlineRead(sum, sq, null, null, null);
                if (cpu) NativeBridge.offlineCpuRead(sum, sq, null, null);
                job.noise = relativeError(sum.asFloatBuffer(), sq.asFloatBuffer(), w * h);
                if (job.noise <= s.noiseThreshold) done = true;
            }
            job.progress = s.samples > 0 ? Math.min(1, pass / (double)s.samples)
                         : s.timeLimit > 0 ? Math.min(1, seconds / s.timeLimit) : 0;
            if (done) break;
        }
        ByteBuffer alb = direct(w, h), nor = direct(w, h), mot = direct(w, h);
        NativeBridge.offlineRead(sum, sq, alb, nor, mot);
        if (cpu) { NativeBridge.offlineCpuStop(); NativeBridge.offlineCpuRead(sum, sq, alb, nor); }
        return new Accumulation(mean(sum.asFloatBuffer(), w * h), mean(alb.asFloatBuffer(), w * h),
                                mean(nor.asFloatBuffer(), w * h), raw(mot.asFloatBuffer(), w * h), pass,
                                gpu, cpu, cpu ? NativeBridge.offlineCpuPasses() : 0, (System.nanoTime() - start) * 1e-9, job.noise);
    }

    /**
     * Noise of the image: the 95th percentile over pixels of the relative standard error of each pixel's mean
     * (luminance), from per-pixel sums and sums of squares of independent estimates. Dark pixels are measured
     * against a floor of 2% of the image's average luminance, so black areas do not hold the render forever.
     * A threshold of 0.02 therefore means: 95% of the pixels are within about 2% (one sigma) of their converged
     * value. For consistent estimators (VCM, PPM, SPPM) this measures the variance, not the merging bias.
     */
    static double relativeError(FloatBuffer sum, FloatBuffer sq, int pixels) {
        double average = 0; int counted = 0;
        for (int i = 0; i < pixels; ++i) {
            double n = sq.get(4 * i + 3);
            if (n > 0) { average += sq.get(4 * i + 1) / n; ++counted; }
        }
        if (counted == 0) return 1;
        average /= counted;
        if (!(average > 0)) return 1;
        final double floor = .02 * average;
        final int bins = 512;                          // log-spaced 1e-5 .. 10
        int[] histogram = new int[bins];
        int total = 0;
        for (int i = 0; i < pixels; ++i) {
            double n = sq.get(4 * i + 3);
            if (n < 2) { histogram[bins - 1]++; ++total; continue; }
            double m = sq.get(4 * i + 1) / n, v = Math.max(0, sq.get(4 * i) / n - m * m) / (n - 1);
            double rel = Math.sqrt(v) / Math.max(Math.abs(m), floor);
            int b = (int)Math.floor((Math.log10(Math.max(rel, 1e-5)) + 5) / 6 * bins);
            histogram[Math.clamp(b, 0, bins - 1)]++; ++total;
        }
        int acc = 0, target = (int)Math.ceil(.95 * total);
        for (int b = 0; b < bins; ++b) {
            acc += histogram[b];
            if (acc >= target) return Math.pow(10, (b + 1) * 6.0 / bins - 5);
        }
        return 10;
    }

    static ByteBuffer direct(int w, int h) { return ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder()); }

    static float[] mean(FloatBuffer b, int pixels) {
        float[] out = new float[3 * pixels];
        for (int i = 0; i < pixels; ++i) {
            float n = Math.max(1f, b.get(4 * i + 3));
            for (int c = 0; c < 3; ++c) out[3 * i + c] = b.get(4 * i + c) / n;
        }
        return out;
    }

    static float[] raw(FloatBuffer b, int pixels) { float[] out = new float[4 * pixels]; b.get(out); return out; }

    static void writeOutputs(Job job, SceneSnapshot scene, Accumulation acc, int w, int h, OfflineSettings s) throws IOException {
        Path dir = job.output();
        Files.createDirectories(dir);
        ExrWriter.write(dir.resolve("beauty.exr"), w, h, acc.beauty());
        ExrWriter.write(dir.resolve("albedo.exr"), w, h, acc.albedo());
        ExrWriter.write(dir.resolve("normal.exr"), w, h, acc.normal());
        float[] shown = acc.beauty();
        if (s.denoiser == OfflineSettings.Denoiser.OIDN) {
            float[] out = denoise(w, h, acc.beauty(), acc.albedo(), acc.normal());
            ExrWriter.write(dir.resolve("denoised.exr"), w, h, out);
            shown = out;
        }
        if (s.png) writePng(dir.resolve("final.png"), w, h, shown, scene.exposure);
        Files.writeString(dir.resolve("render.txt"), manifest(scene, acc, w, h, s));
    }

    /** Effective parameters of a render (what the estimator actually used, not only what was requested). */
    static String manifest(SceneSnapshot scene, Accumulation acc, int w, int h, OfflineSettings s) {
        boolean pt = s.integrator == OfflineSettings.Integrator.PATH || s.integrator == OfflineSettings.Integrator.BRANCHED;
        boolean merging = s.integrator == OfflineSettings.Integrator.VCM || s.integrator == OfflineSettings.Integrator.PPM
                || s.integrator == OfflineSettings.Integrator.SPPM;
        StringBuilder b = new StringBuilder();
        java.util.function.BiConsumer<String, Object> put = (k, v) -> b.append(k).append('=').append(v).append('\n');
        put.accept("estimator", s.estimator());
        put.accept("integrator", s.integrator);
        put.accept("devices_requested", s.devices);
        put.accept("gpu_used", acc.gpu());
        put.accept("cpu_used", acc.cpu());
        put.accept(pt ? "gpu_samples_per_pixel" : "gpu_iterations", acc.gpu() ? acc.samples() : 0);
        put.accept(pt ? "cpu_samples_per_pixel" : "cpu_iterations", acc.cpuPasses());
        put.accept("seconds", String.format(java.util.Locale.ROOT, "%.1f", acc.seconds()));
        put.accept("resolution", w + "x" + h);
        put.accept("strict", s.strict);
        put.accept("max_depth", s.strict || s.maxDepth == 0 ? "none (Russian roulette)" : s.maxDepth);
        put.accept("roulette_from_depth", s.rrDepth);
        put.accept("pixel_filter", s.filterRadius > .5f ? "gaussian radius " + s.filterRadius + " (all integrators)" : "box");
        put.accept("camera_medium", String.format("0x%08x", scene.cameraMedium));
        put.accept("dispersion", s.dispersion + (s.waterDispersion ? " (+water)" : ""));
        put.accept("volumes", s.volumes);
        put.accept("manifold_sampling", pt ? s.manifold : "not used by " + s.integrator);
        put.accept("light_samples", pt ? s.lightSamples : "not used by " + s.integrator);
        put.accept("branching", s.integrator == OfflineSettings.Integrator.BRANCHED ? s.bsdfSplits + " splits to depth " + s.splitDepth : "off");
        put.accept("radiance_clamp", pt && !s.strict && s.clampRadiance > 0 ? s.clampRadiance : "off");
        if (merging) put.accept("merge_radius", s.mergeRadius + " shrinking with alpha " + s.mergeAlpha);
        if (s.integrator == OfflineSettings.Integrator.MLT) put.accept("large_step", s.largeStep);
        put.accept("noise_threshold", s.noiseThreshold > 0 ? s.noiseThreshold + " (95th percentile per-pixel relative error; heuristic, not a convergence proof)" : "off");
        if (acc.noise() >= 0) put.accept("noise_reached", String.format(java.util.Locale.ROOT, "%.4f", acc.noise()));
        int[] o = NativeBridge.offlineOverflow();
        put.accept("storage_overflow", o[0] + o[1] + o[2] + o[3] == 0 ? "none"
                : "light_vertices>16:" + o[0] + " vcm_buffer:" + o[1] + " mlt_splats>32:" + o[2] + " vcm_copy>16:" + o[3]
                  + " (those contributions are missing: the estimate is truncated)");
        put.accept("denoiser", s.denoiser);
        put.accept("raw", "beauty.exr (denoised.exr is post-processed, never the reference)");
        return b.toString();
    }

    static float[] denoise(int w, int h, float[] color, float[] albedo, float[] normal) {
        ByteBuffer c = floats(color), a = floats(albedo), n = floats(normal), o = ByteBuffer.allocateDirect(color.length * 4).order(ByteOrder.nativeOrder());
        NativeBridge.denoiseOidn(w, h, c, a, n, o);
        float[] out = new float[color.length]; o.asFloatBuffer().get(out);
        return out;
    }

    static ByteBuffer floats(float[] v) {
        ByteBuffer b = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder());
        b.asFloatBuffer().put(v);
        return b;
    }

    /** The real-time display curve (filmic shoulder, sRGB) at the exposure of the capture. */
    static void writePng(Path file, int w, int h, float[] rgb, float exposure) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            int i = 3 * ((h - 1 - y) * w + x), p = 0;
            for (int c = 0; c < 3; ++c) {
                float v = Math.max(0, rgb[i + c]) * exposure;
                float film = Math.min(1, Math.max(0, (v * (2.51f * v + .03f)) / (v * (2.43f * v + .59f) + .14f)));
                float g = film <= .0031308f ? 12.92f * film : (float)(1.055 * Math.pow(film, 1 / 2.4) - .055);
                p = p << 8 | Math.round(Math.min(1, Math.max(0, g)) * 255);
            }
            img.setRGB(x, y, p);
        }
        ImageIO.write(img, "png", file.toFile());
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
            try (Writer out = Files.newBufferedWriter(QUEUE.resolve(job.id + ".job"))) { p.store(out, "SpectralGI render job"); }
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
                } catch (NumberFormatException ignored) {}
                jobs.add(j);
            }
        } catch (IOException e) {
            SpectralClient.LOG.warn("Could not read the render queue", e);
        }
    }
}
