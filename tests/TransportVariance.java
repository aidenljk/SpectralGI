import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** Replay a captured camera on the live pipeline. Measure the signed
 * one-frame estimator, including negative primary contributions, before
 * any temporal or display processing. SPECTRALGI_READ_SAMPLE=1 required.
 * Use a separate process per variant to reset the frame sequence. */
public final class TransportVariance {
    static final int W = Integer.getInteger("width", 256), H = Integer.getInteger("height", 144);
    static final int N = W * H, FRAMES = Integer.getInteger("frames", 256);
    static final int FLAGS = Integer.getInteger("flags", 1 | 4 | NativeBridge.SPECTRAL_WALK);
    static final int DEPTH = Integer.getInteger("bounces", 12);
    static final int[] PERIOD = {1, 4, 16, 64};

    static final class Moment {
        final int period;
        final double[] y = new double[N], u = new double[N], v = new double[N];
        double energy, chroma;
        Moment(int period) { this.period = period; }
        void add(int i, double l, double b, double r) {
            y[i] += l;
            u[i] += b;
            v[i] += r;
        }
        void end(int frame) {
            if (frame % period != 0) return;
            double scale = 1. / (period * (double)FRAMES);
            for (int i = 0; i < N; i++) {
                energy += y[i]*y[i]*scale;
                chroma += (u[i]*u[i] + v[i]*v[i])*scale;
                y[i] = u[i] = v[i] = 0;
            }
        }
    }

    static void measure(Path file) throws Exception {
        SceneSnapshot scene = SceneSnapshot.load(file);
        float[] camera = scene.camera.clone();
        camera[13] = W/(float)H;
        camera[27] = 1;
        int natural = Integer.getInteger("naturalWater", -1);
        if (natural >= 0 && camera.length >= 128)
            camera[32] = (int)camera[32] & ~131072 | (natural & 1) << 17;
        scene.uploadRealtime();
        int begin = Integer.getInteger("skip", 0);
        ByteBuffer samples = ByteBuffer.allocateDirect(N*16).order(ByteOrder.nativeOrder());
        double[] rgb = new double[3*N], totals = new double[3], times = new double[FRAMES];
        Moment[] moments = Arrays.stream(PERIOD).filter(k -> FRAMES % k == 0 && FRAMES > k)
                .mapToObj(Moment::new).toArray(Moment[]::new);
        Moment mean = new Moment(FRAMES);
        long negatives = 0;
        double energy = 0, peak = 0;
        for (int frame = 1 - begin; frame <= FRAMES; frame++) {
            double ms = NativeBridge.renderAt(0, W, H, camera, FLAGS, DEPTH, 320, scene.cameraMedium);
            if (frame < 1) continue;
            times[frame-1] = ms;
            NativeBridge.readLinear(samples);
            for (int i = 0; i < N; i++) {
                double r = samples.getFloat(i*16), g = samples.getFloat(i*16+4), b = samples.getFloat(i*16+8);
                if (!Double.isFinite(r+g+b)) throw new AssertionError("Non-finite sample " + i);
                rgb[3*i] += r; rgb[3*i+1] += g; rgb[3*i+2] += b;
                if (Math.min(r, Math.min(g, b)) < 0) negatives++;
                double y = .2126*r + .7152*g + .0722*b;
                energy += y;
                peak = Math.max(peak, y);
                mean.add(i, y, b-g, r-g);
                for (Moment m : moments) m.add(i, y, b-g, r-g);
            }
            for (Moment m : moments) m.end(frame);
        }
        mean.end(FRAMES);
        double count = (double)FRAMES*N;
        for (int i = 0; i < rgb.length; i++) {
            rgb[i] /= FRAMES;
            totals[i%3] += rgb[i]/N;
        }
        String name = file.getFileName().toString().replaceFirst("[.]sgscene$", "");
        Arrays.sort(times);
        System.out.printf("MEAN %s %dx%d n=%d flags=%d p50=%.4f rgb=%.9f,%.9f,%.9f Y=%.9f peak=%.5f neg=%.5f%n",
                name, W, H, FRAMES, FLAGS, times[FRAMES/2], totals[0], totals[1], totals[2],
                energy/count, peak, negatives/count);
        for (Moment m : moments) {
            // Unbiased variance across non-overlapping temporal blocks. For a correlated
            // sequence this measures residual granularity, not independent repetitions.
            double scale = FRAMES / ((FRAMES - m.period) * (double)N);
            System.out.printf("BLOCK %d varY=%.10g varC=%.10g%n", m.period,
                    Math.max(0, (m.energy-mean.energy)*scale), Math.max(0, (m.chroma-mean.chroma)*scale));
        }
        if (Boolean.getBoolean("raw")) {
            ByteBuffer packed = ByteBuffer.allocate(N*12).order(ByteOrder.LITTLE_ENDIAN);
            for (double x : rgb) packed.putFloat((float)x);
            Files.write(Path.of(name+".f32"), packed.array());
        }
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        if (args.length == 0 || W < 8 || H < 8 || (long)W*H > (1<<24) || FRAMES < 2)
            throw new IllegalArgumentException("Supply captures, image size and at least two frames");
        if (!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalArgumentException("Set SPECTRALGI_READ_SAMPLE=1 for pre-history samples");
        NativeBridge.load();
        try {
            for (String file : args) measure(Path.of(file));
        } finally { NativeBridge.close(); }
    }
}
