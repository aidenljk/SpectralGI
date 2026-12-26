import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** An immersed receiver sees a finite solar disc through the moving
 * surface after total internal reflection from a vertical water face.
 * Unfold the receiver across the face for an independent direct control. */
public final class TankSunTest {
    private static final int W = 48, H = 32, N = W * H;
    private static final int SAMPLES = Integer.getInteger("samples", 256);
    private static final boolean REPORT = Boolean.getBoolean("reportOnly");
    private static final float EDGE = -.001f;
    private static final double X = .259, Z = .22;

    private static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    private static void quad(ByteBuffer b, boolean z, float x0, float x1, float y0, float y1, int material) {
        quad(b, z, x0, x1, y0, y1, material, 8);
    }

    private static void quad(ByteBuffer b, boolean z, float x0, float x1, float y0, float y1, int material, float end) {
        for (int i = 0; i < 4; i++) {
            float x = i < 2 ? x0 : x1, t = i == 0 || i == 3 ? -8 : end;
            b.putFloat(z ? -t : x).putFloat(i < 2 ? y0 : y1).putFloat(z ? x : t)
                    .putFloat(material == 0 ? .75f : .25f).putFloat(.5f).putInt(-1);
        }
        b.putInt(material);
    }

    enum Mode { OPEN, VIRTUAL, TANK }
    enum Wall { X, Z, XZ, PARALLEL }

    private static double measure(Mode mode, Wall wall, float time, int seed) {
        var q = buffer(600);
        boolean x = wall == Wall.X || wall == Wall.XZ;
        boolean z = wall != Wall.X, parallel = wall == Wall.PARALLEL;
        float maxX = x && mode == Mode.TANK ? EDGE : 8;
        float maxZ = z && mode == Mode.TANK ? EDGE : 8;
        quad(q, false, -8, 8, 0, 0, 0);
        quad(q, false, -8, maxX, 2, 2, 3, maxZ);
        // Stops block the direct and, in a corner, both singly reflected paths.
        if (x) quad(q, false, -8, -.4f, 2.03f, 2.03f, 5 | 1 << 18);
        if (z) quad(q, true, -8, parallel ? -.032f : -.37f, 2.04f, 2.04f, 5 | 1 << 18);
        // The source direction lies in the side plane. At this phase
        // the waves return sunlight through a 31 mm slot. An unreflected
        // ray from the real receiver hits the opaque stop instead.
        if (parallel) quad(q, true, EDGE, 8, 2.04f, 2.04f, 5 | 1 << 18);
        if (mode == Mode.TANK) {
            if (x) quad(q, false, EDGE, EDGE, 2, 0, 3);
            if (z) quad(q, true, EDGE, EDGE, 2, 0, 3);
        }
        int count = q.position() / 100;
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(2, 1, buffer(8).putInt(0x00ffffff).putInt(0xffa5a5a5).flip());
        NativeBridge.offlineSection(0, 0, 0, q.flip(), count);
        float[] c = new float[32];
        float sign = mode == Mode.VIRTUAL ? 1 : -1;
        if (x) c[0] = EDGE + sign * .12f;
        if (z) c[2] = EDGE + sign * (parallel ? .017f : .14f);
        c[1] = .2f; c[4] = -1; c[6] = 1; c[11] = -1;
        c[12] = parallel ? .003f : .022f; c[13] = (float) W / H;
        double dx = x || parallel ? X : 0, dz = z && !parallel ? Z : 0;
        c[14] = -(float) dx; c[16] = -(float) dz;
        c[15] = (float) Math.sqrt(1 - dx * dx - dz * dz);
        c[17] = 1; c[18] = time; c[19] = 1; c[23] = 64;
        c = GraphicsProgram.compile("spectralgi 1\nsky=0\n").apply(c);
        // A legacy moving surface has the same normal field on both sides
        // of the virtual wall. More recent spectra depend on bank fetch.
        float[] cfg = {2, 3, 1, 1, 0, 8, 0, 0, 0, 0, 0, 64, 8, 0, 0, .5f,
                0, seed, 0, .05f, .75f, .3f, 0, 3, 0, 0, 0};
        NativeBridge.offlineBegin(W, H, cfg, c, null, true);
        ByteBuffer film = buffer(N * 16), square = buffer(N * 16);
        for (int i = 0; i < SAMPLES; i += 16)
            NativeBridge.offlineRender(Math.min(16, SAMPLES - i), 0, 0, W, H);
        NativeBridge.offlineRead(film, square, null, null, null);
        double sum = 0, sum2 = 0, peak = 0;
        for (int i = 0; i < N; i++) {
            if (film.getFloat(i * 16 + 12) != SAMPLES) throw new AssertionError("Sample count");
            double green = film.getFloat(i * 16 + 4) / SAMPLES;
            sum += green / N;
            sum2 += square.getFloat(i * 16 + 4) / ((double) N * SAMPLES);
            peak = Math.max(peak, green);
        }
        double relative = sum == 0 ? 0 : sum2 / (sum * sum) - 1;
        System.out.printf(Locale.ROOT, "%s %s time %.2f green %.8f relative %.4f peak %.5f%n",
                wall, mode, time, sum, relative, peak);
        if (!Double.isFinite(sum + relative)) throw new AssertionError("Invalid film");
        if (!REPORT && relative > 130) throw new AssertionError("Missed a reflected solar image");
        return sum;
    }

    public static void main(String[] args) throws Exception {
        if (SAMPLES < 1) throw new IllegalArgumentException();
        NativeBridge.loadOffline();
        try {
            int seed = Integer.getInteger("seed", 6953);
            for (Wall wall : Wall.values()) {
                float[] times = wall == Wall.PARALLEL ? new float[] {449.375f} : new float[] {-1, 3649.155f, 11.25f};
                if (Math.abs(measure(Mode.OPEN, wall, times[0], seed)) > 1e-6)
                    throw new AssertionError("Stop leaks without a wall");
                for (float t : times) {
                    double a = measure(Mode.VIRTUAL, wall, t, seed += 73);
                    double b = measure(Mode.TANK, wall, t, seed += 73);
                    if (!(a > 0)) throw new AssertionError("Missing control");
                    System.out.printf(Locale.ROOT, "reflected / direct %.7f%n", b / a);
                    if (!REPORT && Math.abs(b / a - 1) > .04)
                        throw new AssertionError("Energy of reflected image");
                }
            }
            if (!REPORT) System.out.println("PASS water side reflections");
        } finally { NativeBridge.offlineClose(); }
    }
}
