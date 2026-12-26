import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** The only illumination below a short awning is a reflection in a
 * pool starting three blocks away. For a still surface a vertical,
 * symmetrically viewed receiver sees the same BSDF and cosine as in
 * direct light from above, attenuated by water's Fresnel factor. */
public final class ShoreSunTest {
    private static final int W = 48, H = 32, N = W * H;
    private static final int SAMPLES = Integer.getInteger("samples", 512);
    private static final double MU = .185;
    private static final boolean REPORT = Boolean.getBoolean("reportOnly");
    private static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    private static void quad(ByteBuffer b, float x0, float x1, float y0, float y1, int material) {
        for (int i = 0; i < 4; i++)
            b.putFloat(i < 2 ? x0 : x1).putFloat(i < 2 ? y0 : y1).putFloat(i == 0 || i == 3 ? -12 : 12)
                    .putFloat(material == 0 ? .75f : .25f).putFloat(.5f).putInt(-1);
        b.putInt(material);
    }

    private static double fresnel(double c) {
        double n = 1.3335, ct = Math.sqrt(1 - (1 - c * c) / (n * n));
        double s = (c - n * ct) / (c + n * ct), p = (n * c - ct) / (n * c + ct);
        return (s * s + p * p) * .5;
    }

    private enum Scene { DIRECT, BLOCKED, POOL, BANK }

    private record Result(double mean, double relativeVariance) {}

    private static Result measure(Scene scene, float time, float wind, int seed) {
        var q = buffer(300);
        quad(q, 0, 0, .9f, 1.1f, 0);
        if (scene != Scene.DIRECT) quad(q, -1.5f, .25f, 1.12f, 1.12f, 5 | 1 << 18);
        if (scene == Scene.BANK || scene == Scene.POOL)
            quad(q, -14, scene == Scene.BANK ? -3 : 1, 0, 0, 3);
        int count = q.position() / 100;
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(2, 1, buffer(8).putInt(0x00ffffff).putInt(0xffa5a5a5).flip());
        NativeBridge.offlineSection(0, 0, 0, q.flip(), count);
        float[] c = new float[32];
        c[0] = -.3f; c[1] = 1; c[3] = 1; c[8] = 1; c[10] = 1;
        c[12] = .05f; c[13] = (float) W / H;
        c[14] = -(float) Math.sqrt(1 - MU * MU); c[15] = (float) MU;
        c[17] = 1; c[18] = time; c[23] = 64;
        if (wind >= 0) c = Environment.from(c).wind(.45f, wind).waves(true, 1).snapshot();
        c = GraphicsProgram.compile("spectralgi 1\nsky=0\n").apply(c);
        float[] cfg = {2, 3, 1, 1, 0, 8, 0, 0, 0, 0, 0, 64, 8, 0, 0, .5f,
                0, seed, 0, .05f, .75f, .3f, 0, 0, 0, 0, 0};
        NativeBridge.offlineBegin(W, H, cfg, c, null, true);
        var film = buffer(N * 16);
        var square = buffer(N * 16);
        for (int i = 0; i < SAMPLES; i += 16)
            NativeBridge.offlineRender(Math.min(16, SAMPLES - i), 0, 0, W, H);
        NativeBridge.offlineRead(film, square, null, null, null);
        double sum = 0, sum2 = 0, peak = 0;
        for (int i = 0; i < N; ++i) {
            if (film.getFloat(i * 16 + 12) != SAMPLES) throw new AssertionError("Sample count");
            double green = film.getFloat(i * 16 + 4) / SAMPLES;
            sum += green;
            sum2 += square.getFloat(i * 16 + 4) / SAMPLES;
            peak = Math.max(peak, green);
        }
        double mean = sum / N, relVar = mean == 0 ? 0 : sum2 / (N * mean * mean) - 1;
        System.out.printf(Locale.ROOT, "%s time %.2f wind %.1f mean %.8f relVar %.3f peak %.6f%n",
                scene, time, wind, mean, relVar, peak);
        if (!Double.isFinite(mean + relVar)) throw new AssertionError("Nonfinite film");
        return new Result(mean, relVar);
    }

    public static void main(String[] args) throws Exception {
        if (SAMPLES < 1) throw new IllegalArgumentException();
        NativeBridge.loadOffline();
        try {
            int seed = Integer.getInteger("seed", 4523);
            Result direct = measure(Scene.DIRECT, -1, -1, seed);
            Result blocked = measure(Scene.BLOCKED, -1, -1, seed);
            if (!(direct.mean > 0) || Math.abs(blocked.mean) > 1e-6)
                throw new AssertionError("Missing direct control or awning leak");
            for (Scene scene : new Scene[] {Scene.POOL, Scene.BANK}) {
                Result reflection = measure(scene, -1, -1, seed += 137);
                double ratio = reflection.mean / direct.mean;
                System.out.printf(Locale.ROOT, "reflected / direct %.8f target %.8f%n", ratio, fresnel(MU));
                if (!REPORT && (Math.abs(ratio - fresnel(MU)) > .009 || reflection.relativeVariance > 50))
                    throw new AssertionError("Reflected solar energy or variance");
            }
            for (float wind : new float[] {-1, 2, 7, 14})
                for (float t : new float[] {2.5f, 13.25f}) {
                    Result moving = measure(Scene.BANK, t, wind, seed += 197);
                    if (!REPORT && (!(moving.mean > 0) || moving.relativeVariance > 2700))
                        throw new AssertionError("Wave reflection or variance");
                }
            if (!REPORT) System.out.println("PASS water reflection from the bank");
        } finally { NativeBridge.offlineClose(); }
    }
}
