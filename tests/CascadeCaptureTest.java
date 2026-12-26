import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Input: a frozen view of a real waterfall, e.g. sheet.sgscene from the waterfall QA shots.
 * Rebuild a CPU scene after switching the fall off and back on. The CPU copy must own
 * both the index and the bin payload, with the same camera-relative coordinates. */
public final class CascadeCaptureTest {
    static final int W = 144, H = 80, N = W * H;
    static final int SAMPLES = Integer.getInteger("spp", 32);
    static final boolean SPRAY = Boolean.parseBoolean(System.getProperty("spray", "true"));
    static final boolean MIST = Boolean.parseBoolean(System.getProperty("mist", "true"));
    record Frame(float[] rgb, double mean) {
        double difference(Frame other) {
            double delta = 0, total = 0;
            for (int i = 0; i < rgb.length; i++) {
                delta += Math.abs(rgb[i] - other.rgb[i]);
                total += Math.abs(rgb[i]);
            }
            return delta / total;
        }
    }

    static Frame measure(SceneSnapshot scene, boolean active, float time, boolean cpu) throws Exception {
        return measure(scene, active, time, cpu, active && SPRAY, true, 157);
    }

    static Frame measure(SceneSnapshot scene, boolean active, float time, boolean cpu,
                         boolean spray, boolean capturedSun, int seed) throws Exception {
        return measure(scene, active, time, cpu, spray, capturedSun, seed, MIST);
    }

    static Frame measure(SceneSnapshot scene, boolean active, float time, boolean cpu,
                         boolean spray, boolean capturedSun, int seed, boolean mist) throws Exception {
        int level = Integer.getInteger("geometry", 0);
        Environment environment = Environment.from(scene.camera).sky(false, 2).clouds(false, 0, 160, 48, 1)
                .waves(true, 0).cascades(active).spray(spray && active).mist(mist && active).clearImpacts().waterGeometry(level);
        // Light the back of the rock for the low-variance control. The original
        // sun produces rare but real glints, checked across seeds separately.
        if (!capturedSun) environment.sun(.88f, .36f, .2f, 1, 0);
        if (Boolean.getBoolean("impact"))
            environment.impact(scene.camera[0] + .2f, scene.camera[1], scene.camera[2], .32f, 1.4f);
        float[] c = environment.snapshot();
        c[13] = (float) W / H;
        c[18] = time;
        float[] settings = {0,3,1,1,0,0,1,1,1,1,0,0,1,0,.012f,.5f,0,seed,
                0,.05f,.75f,.3f,0,scene.cameraMedium & 65535,scene.cameraMedium >>> 16};
        NativeBridge.offlineBegin(W, H, settings, c, null, true);
        ByteBuffer raw = ByteBuffer.allocateDirect(N * 16).order(ByteOrder.nativeOrder());
        if (cpu) {
            NativeBridge.offlineCpuSchedule(0, SAMPLES);
            NativeBridge.offlineCpuStart(6);
            try {
                long limit = System.nanoTime() + 120_000_000_000L;
                while (NativeBridge.offlineCpuPasses() < SAMPLES && System.nanoTime() < limit)
                    Thread.sleep(15);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(raw, null, null, null);
        } else {
            for (int i = 0; i < SAMPLES; i += 8)
                NativeBridge.offlineRender(Math.min(8, SAMPLES - i), 0, 0, W, H);
            NativeBridge.offlineRead(raw, null, null, null, null);
        }
        float[] rgb = new float[3 * N];
        double mean = 0;
        for (int i = 0; i < N; i++) {
            if (raw.getFloat(i * 16 + 12) != SAMPLES) throw new AssertionError("sample count");
            for (int j = 0; j < 3; j++) {
                float v = raw.getFloat(i * 16 + 4 * j) / SAMPLES;
                if (!Float.isFinite(v)) throw new AssertionError("nonfinite result");
                rgb[i * 3 + j] = v;
                mean += v / rgb.length;
            }
        }
        return new Frame(rgb, mean);
    }

    // Use the exact near-surface view (eyemd) from the QA pool.
    // Both the camera flag and the material word are deliberately wrong
    // on one of the two replays. The mesh decides which medium is real.
    static void atEye(SceneSnapshot scene) throws Exception {
        if (Integer.getInteger("geometry", 0) < 1) throw new IllegalArgumentException("enable water geometry");
        float y = scene.camera[1];
        Frame high = null, low = null;
        for (float dy : new float[]{.07f, 0, -.07f}) {
            scene.camera[1] = y + dy;
            scene.camera[19] = 0;
            scene.cameraMedium = 0;
            Frame air = measure(scene, true, 10, false);
            scene.camera[19] = 1;
            scene.cameraMedium = 0x3f76e403;
            Frame water = measure(scene, true, 10, false);
            double error = air.difference(water);
            System.out.printf(Locale.ROOT, "eye y %.5f air %.7g water %.7g MAD %.7g%n",
                    scene.camera[1], air.mean, water.mean, error);
            if (!(error < 1e-6 && air.mean > 0)) throw new AssertionError("stale eye medium");
            if (dy > 0) high = air;
            if (dy < 0) low = air;
        }
        if (!(high.difference(low) > .1)) throw new AssertionError("eye never moved");
        System.out.println("PASS corrected camera crossing and fall field");
    }

    /** Per-seed comparison of raw film energy, with paired standard errors.
     *  -DgpuOnly=true -Dtrials=40 -Dfirst=0 -Dbins=output also writes the
     *  linear luminance images for the equal-sample variance experiment. */
    static void sunlight(SceneSnapshot scene) throws Exception {
        boolean cpu = !Boolean.getBoolean("gpuOnly");
        int n = Integer.getInteger("trials", 6), first = Integer.getInteger("first", 0);
        if (n < 2) throw new IllegalArgumentException("Two or more trials required");
        String bins = System.getProperty("bins");
        double gpuMean = 0, diff = 0, sum = 0;
        for (int i = 0; i < n; ++i) {
            int seed = 157 + 412 * (i + first);
            long start = System.nanoTime();
            Frame gpu = measure(scene, true, 10, false, SPRAY, true, seed);
            double ms = (System.nanoTime() - start) * 1e-6;
            gpuMean += (gpu.mean - gpuMean) / (i + 1);
            if (cpu) {
                Frame host = measure(scene, true, 10, true, SPRAY, true, seed);
                double x = host.mean - gpu.mean, old = diff;
                diff += (x - old) / (i + 1);
                sum += (x - diff) * (x - old);
            }
            if (bins != null) {
                Path dir = Files.createDirectories(Path.of(bins));
                ByteBuffer y = ByteBuffer.allocate(4 * N).order(ByteOrder.LITTLE_ENDIAN);
                for (int k = 0; k < N; ++k) {
                    int j = k * 3;
                    y.putFloat(.2126f * gpu.rgb[j] + .7152f * gpu.rgb[j + 1] + .0722f * gpu.rgb[j + 2]);
                }
                Files.write(dir.resolve("Y-" + seed + ".f32"), y.array());
                System.out.printf(Locale.ROOT, "seed %d %.4f ms%n", seed, ms);
            }
        }
        if (!cpu) return;
        double se = Math.sqrt(sum / (n * (n - 1.)));
        System.out.printf(Locale.ROOT, "sun %d x %d spp GPU %.6f CPU %.6f paired delta %.6g SE %.6g%n",
                n, SAMPLES, gpuMean, gpuMean + diff, diff, se);
        if (!(gpuMean > 0 && Math.abs(diff) <= .01 * gpuMean + 3.5 * se))
            throw new AssertionError("sunlit transport failed");
    }

    public static void main(String[] args) throws Exception {
        SceneSnapshot scene = SceneSnapshot.load(Path.of(args[0]));
        NativeBridge.loadOffline();
        try {
            scene.uploadOffline();
            if (Boolean.getBoolean("eye")) { atEye(scene); return; }
            if (Boolean.getBoolean("gpuOnly")) { sunlight(scene); return; }
            Frame off = measure(scene, false, 10, false);
            Frame on = measure(scene, true, 10, false);
            Frame moving = measure(scene, true, 10.25f, false);
            Frame control = measure(scene, true, 10, false, SPRAY, false, 157);
            Frame cpu = measure(scene, true, 10, true, SPRAY, false, 157);
            if (SPRAY) {
                double wet = control.difference(measure(scene, true, 10, false, false, false, 157));
                System.out.printf(Locale.ROOT, "spray difference %.7g%n", wet);
                if (!(wet > 1e-5)) throw new AssertionError("missing spray");
            }
            if (MIST) {
                Frame clear = measure(scene, true, 10, false, SPRAY, false, 157, false);
                double fog = control.difference(clear);
                System.out.printf(Locale.ROOT, "mist difference %.7g%n", fog);
                if (!(fog > 1e-5)) throw new AssertionError("missing mist");
            }
            double enabled = off.difference(on), motion = on.difference(moving);
            double reset = off.difference(measure(scene, false, 10, false));
            double replay = on.difference(measure(scene, true, 10, false));
            System.out.printf(Locale.ROOT, "MAD enabled %.7g, advanced %.7g, reset %.7g, replay %.7g, control GPU %.6f CPU %.6f%n",
                    enabled, motion, reset, replay, control.mean, cpu.mean);
            if (!(enabled > .015 && motion > .008 && reset < 1e-6 && replay < 1e-6))
                throw new AssertionError("waterfall or stale state");
            if (!(control.mean > 0 && Math.abs(cpu.mean / control.mean - 1) < .055))
                throw new AssertionError("CPU and GPU disagree");
            sunlight(scene);
            System.out.println("PASS reconstructed cascade, replay, disabling and CPU export");
        } finally { NativeBridge.offlineClose(); }
    }
}
