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
        // a paused job continues from its checkpoint (same settings and size only)
        Checkpoint cp = resumable(s) ? Checkpoint.read(job, s, w, h) : null;
        if (cp != null) {
            NativeBridge.offlineResume(cp.sum, cp.sq, cp.alb, cp.nor, cp.pass, cp.iteration);
            System.out.printf(java.util.Locale.ROOT, "[SpectralGI] render %s: resumed at %d samples, %.0f s%n", job.id, cp.pass, cp.seconds);
        }
        Accumulation acc = progressive(job, w, h, s, cp);
        writeOutputs(job, scene, acc, w, h, s);
    }

    /** Pause / resume: every estimator whose state is its per-pixel sums and an iteration index (not SPPM, PSSMLT). */
    static boolean resumable(OfflineSettings s) {
        return s.adaptive || s.integrator != OfflineSettings.Integrator.SPPM && s.integrator != OfflineSettings.Integrator.MLT;
    }

    /**
     * State of a paused photo job (renders/<id>/checkpoint.bin): the GPU + CPU sums, AOV sums, pass count, iteration
     * index and render time. Resuming adds new, independent samples (seeds continue from the iteration index) to the
     * same sums, so the result equals an uninterrupted run of the same length.
     */
    static final class Checkpoint {
        static final int MAGIC = 0x53474350, VERSION = 1;
        ByteBuffer sum, sq, alb, nor; int pass, iteration; double seconds;

        static Path file(Job job) { return job.output().resolve("checkpoint.bin"); }
        static String signature(OfflineSettings s, int w, int h) {
            return new java.util.TreeMap<>(s.save()).toString() + "@" + w + "x" + h;
        }
        static void write(Job job, OfflineSettings s, int w, int h, int pass, int iteration, double seconds,
                          ByteBuffer sum, ByteBuffer sq, ByteBuffer alb, ByteBuffer nor) {
            try {
                Files.createDirectories(job.output());
                Path tmp = file(job).resolveSibling("checkpoint.tmp");
                try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(
                        new java.util.zip.GZIPOutputStream(Files.newOutputStream(tmp), 1 << 16)))) {
                    out.writeInt(MAGIC); out.writeInt(VERSION); out.writeUTF(signature(s, w, h));
                    out.writeInt(pass); out.writeInt(iteration); out.writeDouble(seconds);
                    for (ByteBuffer b : new ByteBuffer[]{sum, sq, alb, nor}) { byte[] a = new byte[w * h * 16]; b.duplicate().clear().get(a); out.write(a); }
                }
                Files.move(tmp, file(job), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                System.out.println("[SpectralGI] render " + job.id + ": checkpoint not written: " + e);
            }
        }
        static Checkpoint read(Job job, OfflineSettings s, int w, int h) {
            Path f = file(job);
            if (!Files.isRegularFile(f)) return null;
            try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(
                    new java.util.zip.GZIPInputStream(Files.newInputStream(f), 1 << 16)))) {
                if (in.readInt() != MAGIC || in.readInt() != VERSION || !in.readUTF().equals(signature(s, w, h))) return null;
                Checkpoint c = new Checkpoint();
                c.pass = in.readInt(); c.iteration = in.readInt(); c.seconds = in.readDouble();
                ByteBuffer[] b = new ByteBuffer[4];
                for (int i = 0; i < 4; ++i) { byte[] a = new byte[w * h * 16]; in.readFully(a); b[i] = direct(w, h); b[i].put(a).flip(); }
                c.sum = b[0]; c.sq = b[1]; c.alb = b[2]; c.nor = b[3];
                return c;
            } catch (IOException | RuntimeException e) {
                System.out.println("[SpectralGI] render " + job.id + ": checkpoint ignored: " + e);
                return null;
            }
        }
    }

    /** samples: GPU passes (PT: samples per pixel; bidirectional: iterations); cpuPasses: CPU iterations or passes. */
    record Accumulation(float[] beauty, float[] albedo, float[] normal, float[] motion, int samples,
                        boolean gpu, boolean cpu, int cpuPasses, double seconds, double noise) {}

    static Accumulation progressive(Job job, int w, int h, OfflineSettings s) { return progressive(job, w, h, s, null); }

    static Accumulation progressive(Job job, int w, int h, OfflineSettings s, Checkpoint cp) {
        long start = System.nanoTime() - (cp != null ? (long)(cp.seconds * 1e9) : 0L);
        int tile = 512, pass = 0;
        ByteBuffer sum = direct(w, h), sq = direct(w, h);
        // Heterogeneous rendering: CPU workers (Embree) run the same estimator; their sums are merged by count.
        // Path / branched path tracing run on the GPU (and CPU); BPT, VCM, PPM, SPPM and MLT run on the CPU workers.
        // With GPU + CPU and a CPU integrator, the GPU adds path-traced samples of the same image.
        // Every integrator runs on the GPU and on the CPU workers; GPU + CPU merges both by sample count.
        // Adaptive is iteration based like the bidirectional integrators (its CPU workers add path-traced samples).
        final boolean bidirectional = s.adaptive || s.integrator != OfflineSettings.Integrator.PATH && s.integrator != OfflineSettings.Integrator.BRANCHED;
        final boolean gpu = s.devices != OfflineSettings.Devices.CPU;
        final boolean cpu = s.devices != OfflineSettings.Devices.GPU;
        if (!gpu) NativeBridge.offlineAov();                  // AOVs + motion for the denoisers (image stays CPU-only)
        if (cpu) NativeBridge.offlineCpuStart(Math.max(1, Runtime.getRuntime().availableProcessors() - 2));
        try {
            return progressiveLoop(job, w, h, s, sum, sq, start, tile, gpu, cpu, bidirectional, cp != null ? cp.pass : 0);
        } finally {
            if (cpu) NativeBridge.offlineCpuStop();          // also when a launch or read throws (idempotent)
        }
    }

    private static Accumulation progressiveLoop(Job job, int w, int h, OfflineSettings s, ByteBuffer sum, ByteBuffer sq, long start,
                                                int tile, boolean gpu, boolean cpu, boolean bidirectional, int resumedPass) {
        int pass = resumedPass;
        long lastCheck = start, lastLog = start, lastSave = System.nanoTime();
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
            // every 5 minutes a checkpoint as well (a crash or a closed game resumes from it, see Checkpoint)
            if (resumable(s) && job.type.equals("photo") && System.nanoTime() - lastSave > 300_000_000_000L) {
                lastSave = System.nanoTime();
                ByteBuffer cs = direct(w, h), cq = direct(w, h), ca = direct(w, h), cn = direct(w, h);
                NativeBridge.offlineRead(cs, cq, ca, cn, null);
                if (cpu) NativeBridge.offlineCpuRead(cs, cq, ca, cn);
                Checkpoint.write(job, s, w, h, pass, NativeBridge.offlineIteration(), (System.nanoTime() - start) * 1e-9, cs, cq, ca, cn);
            }
            // progress in the game log every 30 s (stdout: no game classes here, the queue also runs headless)
            if (System.nanoTime() - lastLog > 30_000_000_000L) {
                lastLog = System.nanoTime();
                System.out.printf(java.util.Locale.ROOT, "[SpectralGI] render %s: %d samples, %.0f s, noise %.4f%s%n", job.id, pass, seconds,
                        job.noise, s.adaptive ? " | " + NativeBridge.offlineAdaptive() : "");
            }
            job.progress = s.samples > 0 ? Math.min(1, pass / (double)s.samples)
                         : s.timeLimit > 0 ? Math.min(1, seconds / s.timeLimit) : 0;
            if (done) break;
        }
        ByteBuffer alb = direct(w, h), nor = direct(w, h), mot = direct(w, h);
        NativeBridge.offlineRead(sum, sq, alb, nor, mot);
        if (cpu) { NativeBridge.offlineCpuStop(); NativeBridge.offlineCpuRead(sum, sq, alb, nor); }
        // paused: keep the state for a later resume (the outputs below are still written: the image so far)
        if (stopRequested && resumable(s) && job.type.equals("photo"))
            Checkpoint.write(job, s, w, h, pass, NativeBridge.offlineIteration(), (System.nanoTime() - start) * 1e-9, sum, sq, alb, nor);
        else try { Files.deleteIfExists(Checkpoint.file(job)); } catch (IOException ignored) {}
        return new Accumulation(mean(sum.asFloatBuffer(), w * h), mean(alb.asFloatBuffer(), w * h),
                                mean(nor.asFloatBuffer(), w * h), raw(mot.asFloatBuffer(), w * h), pass,
                                gpu, cpu, cpu ? NativeBridge.offlineCpuPasses() : 0, (System.nanoTime() - start) * 1e-9, job.noise);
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
    static double relativeError(FloatBuffer sum, FloatBuffer sq, int pixels) {
        final double[] weight = {.2126, .7152, .0722};
        double average = 0; int counted = 0;
        for (int i = 0; i < pixels; ++i) {
            double c = sum.get(4 * i + 3);
            if (c > 0) {
                double y = 0;
                for (int ch = 0; ch < 3; ++ch) y += weight[ch] * sum.get(4 * i + ch) / c;
                average += y; ++counted;
            }
        }
        if (counted == 0) return 1;
        average /= counted;
        if (!(average > 0)) return 1;
        final double floor = .02 * average;
        final int bins = 512;                          // log-spaced 1e-5 .. 10
        int[] histogram = new int[bins];
        int total = 0;
        for (int i = 0; i < pixels; ++i) {
            double n = sq.get(4 * i + 3), c = sum.get(4 * i + 3);
            if (n < 2 || !(c > 0)) { histogram[bins - 1]++; ++total; continue; }
            double var = 0, y = 0;
            for (int ch = 0; ch < 3; ++ch) {
                double m = sum.get(4 * i + ch) / c;
                var += weight[ch] * Math.max(0, sq.get(4 * i + ch) / n - m * m) / (n - 1);
                y += weight[ch] * m;
            }
            double rel = Math.sqrt(var) / Math.max(Math.abs(y), floor);
            if (!Double.isFinite(rel)) rel = 10;
            int b = (int)Math.floor((Math.log10(Math.max(rel, 1e-5)) + 5) / 6 * bins);
            histogram[Math.clamp(b, 0, bins - 1)]++; ++total;
        }
        return Math.max(percentile(histogram, total, .95, bins), .25 * percentile(histogram, total, .995, bins));
    }

    private static double percentile(int[] histogram, int total, double q, int bins) {
        int acc = 0, target = (int)Math.ceil(q * total);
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
        boolean pt = !s.adaptive && (s.integrator == OfflineSettings.Integrator.PATH || s.integrator == OfflineSettings.Integrator.BRANCHED);
        boolean merging = s.adaptive ? s.adaptiveMerging : s.integrator == OfflineSettings.Integrator.VCM || s.integrator == OfflineSettings.Integrator.PPM
                || s.integrator == OfflineSettings.Integrator.SPPM;
        Object integratorName = s.adaptive ? "ADAPTIVE (" + (s.adaptiveMerging ? "consistent: guided PT / BPT / VCM" : "unbiased: guided PT / BPT") + ")" : s.integrator;
        StringBuilder b = new StringBuilder();
        java.util.function.BiConsumer<String, Object> put = (k, v) -> b.append(k).append('=').append(v).append('\n');
        put.accept("estimator", s.estimator());
        put.accept("integrator", integratorName);
        if (s.adaptive) {
            String a = NativeBridge.offlineAdaptive();
            put.accept("adaptive", a == null || a.isEmpty() ? "no GPU iterations" : a);
            put.accept("adaptive_rules", "per 16x16 tile per iteration one technique set (guided path tracing with k samples, or guided"
                    + " bidirectional: VCM, or connections + light tracing when unbiased), fixed from finished iterations only; MIS over the"
                    + " pixel's own set (light-tracing splats only reach bidirectional pixels); guides frozen during an iteration, defensive"
                    + " BSDF mixture >= 0.5 with a uniform floor; measuring iterations stay out of the image; samples averaged per pixel");
        }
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
        put.accept("manifold_sampling", pt ? s.manifold : "not used by " + integratorName);
        put.accept("light_samples", pt ? s.lightSamples : "not used by " + integratorName);
        put.accept("branching", !s.adaptive && s.integrator == OfflineSettings.Integrator.BRANCHED ? s.bsdfSplits + " splits to depth " + s.splitDepth : "off");
        put.accept("radiance_clamp", pt && !s.strict && s.clampRadiance > 0 ? s.clampRadiance : "off");
        if (merging) put.accept("merge_radius", s.mergeRadius + " shrinking with alpha " + s.mergeAlpha);
        if (!s.adaptive && s.integrator == OfflineSettings.Integrator.MLT) put.accept("large_step", s.largeStep);
        put.accept("noise_threshold", s.noiseThreshold > 0 ? s.noiseThreshold
                + " (max of the 95th and 1/4 of the 99.5th percentile of the per-pixel relative error, all channels; heuristic, not a convergence proof)" : "off");
        if (acc.noise() >= 0) put.accept("noise_reached", String.format(java.util.Locale.ROOT, "%.4f", acc.noise()));
        int[] o = NativeBridge.offlineOverflow();
        put.accept("subsampled", o[0] + o[1] + o[2] + o[3] == 0 ? "none"
                : "light_vertices>16:" + o[0] + " vcm_buffer_regrown:" + o[1] + " mlt_splats>31:" + o[2] + " vcm_copy>16:" + o[3]
                  + " (fixed-capacity stores kept a weighted uniform subset: unbiased, more variance)");
        put.accept("model", "estimates are with respect to the scene model (RGB textures upsampled to reflectance spectra,"
                + " procedural water waves, atmosphere: haze sphere 96 / fog sphere 512 blocks around the camera,"
                + " water beyond the snapshot up to its bounding sphere)");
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
