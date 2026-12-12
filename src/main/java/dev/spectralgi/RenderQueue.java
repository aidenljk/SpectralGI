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
        public volatile boolean progressEstimated;  // progress from the error's convergence (no sample / time budget)
        public volatile int samples;
        public volatile double noise = -1;          // last relative standard error of the image mean
        public volatile double relMse = -1, mape = -1, rmse = -1, seconds = -1;   // estimated errors (metrics)
        public volatile Preview preview;            // live image of a running photo job (worker thread)
        public int order;                           // queue position (lower renders first)
        volatile float exposure = 1;                // the snapshot's exposure (preview display curve)
        Path output() { return RENDERS.resolve(id); }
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
    record Metrics(double noise, double relMse, double mape, double rmse) {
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
    private static Thread worker;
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
        Files.createDirectories(target.toAbsolutePath().getParent());
        Properties p = job.settings.save();
        p.setProperty("type", job.type); p.setProperty("id", job.id);
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(target))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("job.properties"));
            var bytes = new java.io.ByteArrayOutputStream(); p.store(bytes, "SpectralGI exported render job"); zip.write(bytes.toByteArray());
            zip.closeEntry();
            if (Files.isDirectory(job.scene)) {
                try (Stream<Path> files = Files.walk(job.scene)) {
                    for (Path f : files.filter(Files::isRegularFile).toList()) {
                        zip.putNextEntry(new java.util.zip.ZipEntry("scene/" + job.scene.relativize(f).toString().replace('\\', '/')));
                        Files.copy(f, zip); zip.closeEntry();
                    }
                }
            } else {
                zip.putNextEntry(new java.util.zip.ZipEntry("scene.sgscene"));
                Files.copy(job.scene, zip); zip.closeEntry();
            }
        }
    }

    /** A new pending job from an exported zip; its scene goes to spectralgi/imported/<new id>[.sgscene]. */
    static synchronized Job importJob(Path source) throws IOException {
        if (jobs.isEmpty()) load();
        Properties p = new Properties();
        Path tmp = Files.createTempDirectory("spectralgi-import");
        try {
            boolean folder = false;
            long unpacked = 0; int entries = 0;
            try (var zip = new java.util.zip.ZipInputStream(Files.newInputStream(source))) {
                for (var e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
                    if (e.isDirectory()) continue;
                    Path out = tmp.resolve(e.getName()).normalize();
                    if (!out.startsWith(tmp)) throw new IOException("bad entry " + e.getName());    // no path escapes
                    Files.createDirectories(out.getParent());
                    // (a crafted archive must not fill the disk: scenes are tens of megabytes, recordings a few gigabytes)
                    if (++entries > 200_000) throw new IOException("the export holds too many files");
                    unpacked += Files.copy(zip, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    if (unpacked > (32L << 30)) throw new IOException("the export unpacks to more than 32 GB");
                    if (e.getName().startsWith("scene/")) folder = true;
                }
            }
            Path props = tmp.resolve("job.properties");
            if (!Files.isRegularFile(props)) throw new IOException("not a SpectralGI job export (job.properties missing)");
            try (Reader in = Files.newBufferedReader(props)) { p.load(in); }
            // the id names files and folders (queue/<id>.job, renders/<id>/, imported/<id>): letters, digits, '-' and
            // '_' only - a '.' let an id like ".." resolve to the parent folder and the import overwrite files there
            String base = safeId(p.getProperty("id", "imported"));
            String id = base;
            for (int n = 2; Files.exists(QUEUE.resolve(id + ".job")) || jobExists(id); ++n) id = base + "-" + n;
            Files.createDirectories(IMPORTED);
            Path scene;
            if (!IMPORTED.resolve(id).normalize().getParent().equals(IMPORTED.normalize())) throw new IOException("bad job id " + id);
            if (folder) {
                scene = IMPORTED.resolve(id);
                Path src = tmp.resolve("scene");
                try (Stream<Path> files = Files.walk(src)) {
                    for (Path f : files.filter(Files::isRegularFile).toList()) {
                        Path to = scene.resolve(src.relativize(f).toString());
                        Files.createDirectories(to.getParent());
                        Files.copy(f, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            } else {
                Path src = tmp.resolve("scene.sgscene");
                if (!Files.isRegularFile(src)) throw new IOException("the export holds no scene");
                scene = IMPORTED.resolve(id + ".sgscene");
                Files.copy(src, scene, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Job j = new Job();
            j.id = id; j.type = p.getProperty("type", "photo"); j.scene = scene; j.settings = OfflineSettings.load(p);
            add(j);
            return j;
        } finally {
            try (Stream<Path> files = Files.walk(tmp)) { files.sorted(Comparator.reverseOrder()).forEach(f -> { try { Files.delete(f); } catch (IOException ignored) {} }); }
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
                Files.move(job.output(), RENDERS.resolve(job.id + "-" + stamp));
            }
        } catch (IOException e) {
            SpectralClient.LOG.warn("Could not keep the previous outputs of {}", job.id, e);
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
            boolean used = Files.exists(QUEUE.resolve(id + ".job")) || jobs.stream().anyMatch(j -> j.id.equals(id));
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
        OfflineSettings s = job.settings.copy();            // what this run uses, whatever an open editor does
        int w = s.width > 0 ? s.width : scene.width, h = s.height > 0 ? s.height : scene.height;
        scene.camera[13] = (float)w / h;
        job.exposure = scene.exposure;
        scene.upload();
        NativeBridge.offlineWarmAdaptive(0);                // a photo always starts cold (a cinema job may have stopped mid-way)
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
     * same sums. Adaptive retrains its guides, so decisions need not match an uninterrupted run.
     */
    static final class Checkpoint {
        static final int MAGIC = 0x53474350, VERSION = 2;       // 2: + CPU passes (1 is still read)
        ByteBuffer sum, sq, alb, nor; int pass, iteration, cpuPasses = -1; double seconds;

        static Path file(Job job) { return job.output().resolve("checkpoint.bin"); }
        /** Settings that do not change the estimate (stop conditions, outputs, denoiser) are not part of it: a new stop
         *  option once made every saved checkpoint unusable. */
        static final java.util.Set<String> NOT_IMAGE = java.util.Set.of("samples", "timeLimit", "noiseThreshold", "stopMetric",
                "denoiser", "png", "exr", "fps", "devices", "eye", "look", "shaderPack");
        static String signature(OfflineSettings s, int w, int h) {
            java.util.TreeMap<Object, Object> p = new java.util.TreeMap<>(s.save());
            NOT_IMAGE.forEach(p::remove);
            return p + "@" + w + "x" + h;
        }
        /** The old form (every property): checkpoints written before the stop options existed. */
        static String legacySignature(OfflineSettings s, int w, int h) {
            java.util.TreeMap<Object, Object> p = new java.util.TreeMap<>(s.save());
            p.remove("stopMetric");
            return p + "@" + w + "x" + h;
        }
        static String fullSignature(OfflineSettings s, int w, int h) { return new java.util.TreeMap<>(s.save()).toString() + "@" + w + "x" + h; }
        static void write(Job job, OfflineSettings s, int w, int h, int pass, int iteration, double seconds,
                          ByteBuffer sum, ByteBuffer sq, ByteBuffer alb, ByteBuffer nor) {
            try {
                Files.createDirectories(job.output());
                Path tmp = file(job).resolveSibling("checkpoint.tmp");
                try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(
                        new java.util.zip.GZIPOutputStream(Files.newOutputStream(tmp), 1 << 16)))) {
                    out.writeInt(MAGIC); out.writeInt(VERSION); out.writeUTF(signature(s, w, h));
                    out.writeInt(pass); out.writeInt(iteration); out.writeDouble(seconds);
                    out.writeInt(s.devices != OfflineSettings.Devices.GPU ? NativeBridge.offlineCpuPasses() : 0);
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
                if (in.readInt() != MAGIC) return null;
                final int version = in.readInt();
                if (version < 1 || version > VERSION) return null;
                String stored = in.readUTF();
                if (!stored.equals(signature(s, w, h)) && !stored.equals(legacySignature(s, w, h)) && !stored.equals(fullSignature(s, w, h))) return null;
                Checkpoint c = new Checkpoint();
                c.pass = in.readInt(); c.iteration = in.readInt(); c.seconds = in.readDouble();
                if (version >= 2) c.cpuPasses = in.readInt();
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
                        boolean gpu, boolean cpu, int cpuPasses, double seconds, double noise, Metrics metrics) {}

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
        if (cpu) {
            // a resumed job's CPU passes continue where they stopped (new seeds; radius schedule of CPU VCM / PPM goes
            // on). Checkpoints without the CPU count: the GPU pass count, which is at least the CPU's in GPU + CPU runs.
            NativeBridge.offlineCpuResume(cp == null ? 0 : cp.cpuPasses >= 0 ? cp.cpuPasses : cp.pass);
            NativeBridge.offlineCpuStart(Math.max(1, Runtime.getRuntime().availableProcessors() - 2));
        }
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
            if (gpu && bidirectional) {
                // Zero is meaningful during Adaptive warm-up, even for a one-iteration photo.
                pass = NativeBridge.offlinePasses();
                if (!s.adaptive) pass = Math.max(1, pass);  // MLT: mutations per pixel
            }
            if (cpu && !gpu) pass = Math.max(pass - 1, NativeBridge.offlineCpuPasses());
            job.samples = pass;
            double seconds = (System.nanoTime() - start) * 1e-9;
            boolean done = s.samples > 0 && pass >= s.samples;
            // a time limit stops only once the image has samples: Adaptive's measuring iterations (20 at a cold start or
            // a cinema frame that decides again) never enter the image, and a short cinema frame (1 s per frame previews)
            // used to end inside them as a black frame (also the next frames: the warm start needs finished decisions)
            if (s.timeLimit > 0 && seconds >= s.timeLimit) {
                if (!(gpu && s.adaptive) || pass > 0) done = true;
                else if (seconds >= 10.0 * s.timeLimit + 60)
                    throw new IllegalStateException("Adaptive timed out before the first image iteration");
            }
            job.seconds = seconds;
            // Error estimates (and the error threshold): GPU and CPU accumulations together (CPU integrators keep
            // their own sums), every 2 s (also the live preview); the threshold counts from 16 passes on.
            Metrics metrics = null;
            if (pass >= 2 && System.nanoTime() - lastCheck >= 2_000_000_000L) {
                lastCheck = System.nanoTime();
                NativeBridge.offlineRead(sum, sq, null, null, null);
                if (cpu) NativeBridge.offlineCpuRead(sum, sq, null, null);
                metrics = metrics(sum.asFloatBuffer(), sq.asFloatBuffer(), w * h);
                job.noise = metrics.noise(); job.relMse = metrics.relMse(); job.mape = metrics.mape(); job.rmse = metrics.rmse();
                if (job.type.equals("photo")) job.preview = preview(sum.asFloatBuffer(), w, h, job.exposure, ++previewVersion, s.look);
                if (s.noiseThreshold > 0 && pass >= 16 && metrics.of(s.stopMetric) <= s.noiseThreshold) done = true;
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
                System.out.printf(java.util.Locale.ROOT, "[SpectralGI] render %s: %d samples, %.0f s, noise %.4f relMSE %.3g MAPE %.4f RMSE %.4f%s%n",
                        job.id, pass, seconds, job.noise, job.relMse, job.mape, job.rmse, s.adaptive ? " | " + NativeBridge.offlineAdaptive() : "");
            }
            // progress: the larger of the budgets' fractions; with only an error threshold, its estimated fraction
            double budget = Math.max(s.samples > 0 ? Math.min(1, pass / (double)s.samples) : 0, s.timeLimit > 0 ? Math.min(1, seconds / s.timeLimit) : 0);
            if (s.samples == 0 && s.timeLimit == 0 && s.noiseThreshold > 0) {
                if (metrics != null) { job.progress = Math.min(.999, metrics.progress(s.stopMetric, s.noiseThreshold)); job.progressEstimated = true; }
            } else { job.progress = budget; job.progressEstimated = false; }
            if (done) break;
        }
        ByteBuffer alb = direct(w, h), nor = direct(w, h), mot = direct(w, h);
        NativeBridge.offlineRead(sum, sq, alb, nor, mot);
        if (cpu) { NativeBridge.offlineCpuStop(); NativeBridge.offlineCpuRead(sum, sq, alb, nor); }
        Metrics last = metrics(sum.asFloatBuffer(), sq.asFloatBuffer(), w * h);           // the final image's estimates
        job.noise = last.noise(); job.relMse = last.relMse(); job.mape = last.mape(); job.rmse = last.rmse();
        job.seconds = (System.nanoTime() - start) * 1e-9;
        if (job.type.equals("photo")) job.preview = preview(sum.asFloatBuffer(), w, h, job.exposure, ++previewVersion, s.look);
        // paused: keep the state for a later resume (the outputs below are still written: the image so far)
        if (stopRequested && resumable(s) && job.type.equals("photo"))
            Checkpoint.write(job, s, w, h, pass, NativeBridge.offlineIteration(), (System.nanoTime() - start) * 1e-9, sum, sq, alb, nor);
        else try { Files.deleteIfExists(Checkpoint.file(job)); } catch (IOException ignored) {}
        return new Accumulation(mean(sum.asFloatBuffer(), w * h), mean(alb.asFloatBuffer(), w * h),
                                mean(nor.asFloatBuffer(), w * h), raw(mot.asFloatBuffer(), w * h), pass,
                                gpu, cpu, cpu ? NativeBridge.offlineCpuPasses() : 0, (System.nanoTime() - start) * 1e-9, job.noise, last);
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

    static Metrics metrics(FloatBuffer sum, FloatBuffer sq, int pixels) {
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
        if (counted == 0) return new Metrics(1, 1, 1, 1);
        average /= counted;
        if (!(average > 0)) return new Metrics(1, 1, 1, 1);
        final double floor = .02 * average;
        final int bins = 512;                          // log-spaced 1e-5 .. 10
        int[] histogram = new int[bins];
        int total = 0, valid = 0;
        double relSum = 0, apeSum = 0, varSum = 0;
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
            if (Double.isFinite(var)) {
                relSum += var / (y * y + floor * floor);
                apeSum += Math.sqrt(2 / Math.PI) * rel;
                varSum += var; ++valid;
            }
        }
        double noise = Math.max(percentile(histogram, total, .95, bins), .25 * percentile(histogram, total, .995, bins));
        if (valid == 0) return new Metrics(noise, 1, 1, 1);
        return new Metrics(noise, relSum / valid, apeSum / valid, Math.sqrt(varSum / valid) / average);
    }

    /** Live image for the queue screens: box-filtered down to at most 480 x 270, the PNG's display curve. */
    static Preview preview(FloatBuffer sum, int w, int h, float exposure, long version, boolean look) {
        int f = Math.max(1, Math.max((w + 479) / 480, (h + 269) / 270)), pw = Math.max(1, w / f), ph = Math.max(1, h / f);
        // box-filtered linear means (renderer row order: bottom row first), then the PNG's display mapping at this size
        float[] small = new float[3 * pw * ph];
        for (int y = 0; y < ph; ++y) for (int x = 0; x < pw; ++x) {
            double r = 0, g = 0, b = 0; int k = 0;
            for (int dy = 0; dy < f; ++dy) for (int dx = 0; dx < f; ++dx) {
                int sx = x * f + dx, sy = y * f + dy;
                if (sx >= w || sy >= h) continue;
                int i = 4 * (sy * w + sx); float c = Math.max(1f, sum.get(i + 3));
                r += sum.get(i) / c; g += sum.get(i + 1) / c; b += sum.get(i + 2) / c; ++k;
            }
            k = Math.max(1, k);
            int o = 3 * (y * pw + x);
            small[o] = (float)(r / k); small[o + 1] = (float)(g / k); small[o + 2] = (float)(b / k);
        }
        float[] shown = displayLinear(small, pw, ph, exposure, look);
        int[] out = new int[pw * ph];
        for (int y = 0; y < ph; ++y) for (int x = 0; x < pw; ++x) {
            int o = 3 * ((ph - 1 - y) * pw + x);
            out[y * pw + x] = 0xFF000000 | display(shown[o + 2], 1f) << 16 | display(shown[o + 1], 1f) << 8 | display(shown[o], 1f);
        }
        return new Preview(pw, ph, out, version);
    }
    static int display(double value, float exposure) {
        float v = (float)Math.max(0, value) * exposure;
        if (!Float.isFinite(v)) v = 0;
        float film = Math.min(1, Math.max(0, (v * (2.51f * v + .03f)) / (v * (2.43f * v + .59f) + .14f)));
        float g = film <= .0031308f ? 12.92f * film : (float)(1.055 * Math.pow(film, 1 / 2.4) - .055);
        return Math.round(Math.min(1, Math.max(0, g)) * 255);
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
        // view depth of the first surface (blocks, 0 = sky) as a grey image: compositing, and shader packs' post-processing
        float[] depth = depthOf(acc, w, h);
        if (depth != null) {
            float[] grey = new float[3 * w * h];
            for (int i = 0; i < w * h; ++i) grey[3 * i] = grey[3 * i + 1] = grey[3 * i + 2] = depth[i];
            ExrWriter.write(dir.resolve("depth.exr"), w, h, grey);
        }
        float[] shown = acc.beauty();
        // a still has no previous frame: the temporal denoiser (cinema) means the single-frame one here (it used to be
        // accepted and silently skipped)
        if (s.denoiser != OfflineSettings.Denoiser.NONE) {
            float[] out = denoise(w, h, acc.beauty(), acc.albedo(), acc.normal());
            ExrWriter.write(dir.resolve("denoised.exr"), w, h, out);
            shown = out;
        }
        if (s.png) {
            float[] display = displayLinear(shown, w, h, scene.exposure, s.look);
            writePng(dir.resolve("final.png"), w, h, display, 1f);
            PostHook hook = postHook;
            if (hook != null && !s.shaderPack.isEmpty())
                hook.apply(dir.resolve("final-post.png"), w, h, display, 1f, s.shaderPack, new PostView(depth, scene.camera));
        }
        Files.writeString(dir.resolve("render.txt"), manifest(scene, acc, w, h, s));
    }

    /** Effective parameters of a render (what the estimator actually used, not only what was requested). */
    static String manifest(SceneSnapshot scene, Accumulation acc, int w, int h, OfflineSettings s) {
        boolean pt = !s.adaptive && (s.integrator == OfflineSettings.Integrator.PATH || s.integrator == OfflineSettings.Integrator.BRANCHED);
        boolean merging = s.adaptive ? s.usesAdaptiveMerging() : s.integrator == OfflineSettings.Integrator.VCM || s.integrator == OfflineSettings.Integrator.PPM
                || s.integrator == OfflineSettings.Integrator.SPPM;
        Object integratorName = s.adaptive ? "ADAPTIVE (" + (merging ? "consistent: guided PT / BPT / VCM" : "unbiased: guided PT / BPT") + ")" : s.integrator;
        StringBuilder b = new StringBuilder();
        java.util.function.BiConsumer<String, Object> put = (k, v) -> b.append(k).append('=').append(v).append('\n');
        put.accept("estimator", s.estimator());
        put.accept("integrator", integratorName);
        put.accept("seed", s.seed);
        if (s.adaptive) {
            String a = NativeBridge.offlineAdaptive();
            put.accept("adaptive", a == null || a.isEmpty() ? "no GPU iterations" : a);
            if (s.adaptiveForce != 0) put.accept("adaptive_force", s.adaptiveForce);
            if (acc.gpu()) put.accept("adaptive_shared_packet", merging ? "shifted golden ratio" : "fresh per BPT iteration");
            put.accept("adaptive_rules", "per 16x16 tile per iteration one technique set (guided path tracing with k samples, or guided"
                    + " bidirectional: VCM, or connections + light tracing when unbiased), fixed from finished iterations only; MIS over the"
                    + " pixel's own set; consistent setting: path-traced pixels hand the paths whose last non-delta vertex is followed by"
                    + " specular events and a small light to photon estimators of the shared light pass (merging; connections and light"
                    + " tracing of medium photons with MIS, or a camera beam in water), a partition by that vertex; guides frozen during an iteration, defensive"
                    + " BSDF mixture >= 0.5 with a uniform floor; measuring iterations stay out of the image; equal weight per image iteration"
                    + " after averaging the tile's samples; fixed-count guarantees do not cover time or error stops");
        }
        put.accept("devices_requested", s.devices);
        put.accept("gpu_used", acc.gpu());
        put.accept("cpu_used", acc.cpu());
        put.accept(pt ? "gpu_samples_per_pixel" : "gpu_iterations", acc.gpu() ? acc.samples() : 0);
        put.accept(pt ? "cpu_samples_per_pixel" : "cpu_iterations", acc.cpuPasses());
        put.accept("seconds", String.format(java.util.Locale.ROOT, "%.1f", acc.seconds()));
        put.accept("resolution", w + "x" + h);
        put.accept("strict", s.adaptive || s.strict);
        put.accept("max_depth", s.adaptive || s.strict || s.maxDepth == 0 ? "none (Russian roulette)" : s.maxDepth);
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
        put.accept("error_threshold", s.noiseThreshold > 0 ? s.stopMetric + " <= " + s.noiseThreshold : "off");
        put.accept("noise_definition", "max of the 95th and 1/4 of the 99.5th percentile of the per-pixel relative standard error, all channels");
        if (acc.noise() >= 0) put.accept("noise_reached", String.format(java.util.Locale.ROOT, "%.4f", acc.noise()));
        if (acc.metrics() != null) {
            Metrics m = acc.metrics();
            put.accept("relmse_estimated", String.format(java.util.Locale.ROOT, "%.4g", m.relMse()));
            put.accept("mape_estimated", String.format(java.util.Locale.ROOT, "%.4f", m.mape()));
            put.accept("rmse_estimated_relative", String.format(java.util.Locale.ROOT, "%.4f", m.rmse()));
            put.accept("error_estimates", "from the estimator's own per-pixel variance (no reference image): expected error against the exact"
                    + " image for unbiased estimators; consistent ones (merging) exclude the merging bias. relMSE = mean V/(mean^2+floor^2),"
                    + " MAPE = mean sqrt(2/pi) sqrt(V)/max(mean,floor), RMSE = sqrt(mean V)/image average, floor = 2% of the image average");
        }
        int[] o = NativeBridge.offlineOverflow();
        put.accept("subsampled", o[0] + o[1] + o[2] + o[3] == 0 ? "none"
                : "light_vertices>16:" + o[0] + " vcm_buffer_regrown:" + o[1] + " mlt_splats>31:" + o[2] + " vcm_copy>16:" + o[3]
                  + " (fixed-capacity stores kept a weighted uniform subset: unbiased, more variance)");
        put.accept("model", "estimates are with respect to the scene model (RGB textures upsampled to reflectance spectra,"
                + " procedural water waves, atmosphere: haze sphere 96 / fog sphere 512 blocks around the camera,"
                + " water beyond the snapshot up to its bounding sphere)");
        put.accept("denoiser", s.denoiser);
        put.accept("raw", "beauty.exr (denoised.exr is post-processed, never the reference)");
        put.accept("png_light_look", s.look ? "on (bloom / night look, display only)" : "off");
        put.accept("png_shader_pack", s.shaderPack.isEmpty() ? "none"
                : OfflineSettings.PACK_REALTIME.equals(s.shaderPack) ? "same as real time (final-post.png)"
                : s.shaderPack + " (final-post.png)");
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

    /** Set by the game (ShaderPost): the shader pack's post-processing of a finished photo -> final-post.png. Headless tools
     *  leave it null (no game classes on this path). rgb: linear, renderer row order; exposure: the capture's; pack: the
     *  job's choice (OfflineSettings.shaderPack: a pack name, or OfflineSettings.PACK_REALTIME). */
    interface PostHook { void apply(Path file, int w, int h, float[] rgb, float exposure, String pack, PostView view); }
    static volatile PostHook postHook;
    /** What a shader pack needs besides the picture to post-process an offline render like a game frame: the view depth of
     *  the first surface per pixel (blocks along the camera axis, renderer row order, 0 = sky; null: the render has none)
     *  and the frame's camera block (CameraFrame layout: position, axes, field of view, sun, time, weather). */
    record PostView(float[] depth, float[] camera) {}

    /** The view depth plane of a render (third channel of the motion AOV); null when it holds no surface at all (old
     *  checkpoints, renders without the AOV pass). */
    static float[] depthOf(Accumulation acc, int w, int h) {
        float[] m = acc.motion();
        if (m == null || m.length < 4 * w * h) return null;
        float[] d = new float[w * h];
        boolean any = false;
        for (int i = 0; i < w * h; ++i) { d[i] = Math.max(0, m[4 * i + 2]); any |= d[i] > 0; }
        return any ? d : null;
    }

    /** Display-relative linear image (1 = display white, renderer row order) for PNG outputs and the shader pack, at the
     *  capture's exposure; look: with the light look of the real-time display (bloom, night look; Look). */
    static float[] displayLinear(float[] rgb, int w, int h, float exposure, boolean look) {
        if (look) { float[] out = Look.image(rgb, w, h, exposure); if (out != null) return out; }
        float[] out = new float[3 * w * h];
        for (int i = 0; i < out.length; ++i) out[i] = Math.max(0, rgb[i]) * exposure;
        return out;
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
            if (job.relMse >= 0) p.setProperty("relMseReached", Double.toString(job.relMse));
            if (job.mape >= 0) p.setProperty("mapeReached", Double.toString(job.mape));
            if (job.rmse >= 0) p.setProperty("rmseReached", Double.toString(job.rmse));
            if (job.seconds >= 0) p.setProperty("secondsDone", Double.toString(job.seconds));
            p.setProperty("order", Integer.toString(job.order));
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
