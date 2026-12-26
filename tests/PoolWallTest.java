import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** The sun only sees the exposed side of an opaque pool wall.
 * Extending a horizontal liquid cap past the far side changes the
 * height hint on the voxel boundary but leaves that light path alone. */
public final class PoolWallTest {
    static final int W = 48, H = 32, N = W * H;
    static final int SAMPLES = Integer.getInteger("samples", 384);
    static final boolean REPORT = Boolean.getBoolean("reportOnly");
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void put(ByteBuffer b, boolean swap, float x, float y, float z, int word) {
        b.putFloat(swap ? -z : x).putFloat(y).putFloat(swap ? x : z);
        b.putFloat(word == 0 ? .75f : .25f).putFloat(.5f).putInt(-1);
    }
    static double measure(boolean swap, boolean extended, float time, int seed, boolean manifold) {
        final float level = 3.888f;
        var mesh = buffer(200);
        for (int i = 0; i < 4; i++)
            put(mesh, swap, i < 2 ? -16 : extended ? 12 : 6, level, i == 0 || i == 3 ? -16 : 16, 3);
        mesh.putInt(3);
        for (int i = 0; i < 4; i++)
            put(mesh, swap, 6, i == 0 || i == 3 ? 0 : level, i < 2 ? -16 : 16, 0);
        mesh.putInt(0);
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(2, 1, buffer(8).putInt(0x00ffffff).putInt(0xffbababa).flip());
        NativeBridge.offlineSection(0, 0, 0, mesh.flip(), 2);
        float[] c = new float[32];
        c[0] = swap ? 2.16f : 5.5f; c[2] = swap ? 5.5f : -2.16f; c[1] = 1.867f;
        c[swap ? 5 : 3] = 1; c[swap ? 6 : 8] = swap ? -1 : 1; c[10] = 1;
        c[12] = .24f; c[13] = (float) W / H;
        c[swap ? 16 : 14] = -.93969262f; c[15] = .34202014f;
        c[17] = 1; c[18] = time; c[19] = 1; c[23] = 64;
        c = GraphicsProgram.compile("spectralgi 1\nsky=0\n").apply(c);
        float[] cfg = {2, 3, 1, 1, 0, 8, 0, 0, 0, 1, 0, 64, 8, 0, 0, .5f,
                0, seed, 0, .05f, .75f, .3f, manifold ? 1 : 0, 3, 0, 0, 0};
        NativeBridge.offlineBegin(W, H, cfg, c, null, true);
        var film = buffer(N * 16);
        var square = buffer(N * 16);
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
        double variance = sum2 / (sum * sum) - 1;
        System.out.printf(Locale.ROOT, "%s %s %s t %.3f green %.7f CV2 %.6f peak %.6f%n",
                manifold ? "MNEE" : "path", swap ? "Z" : "X", extended ? "beyond" : "edge", time, sum, variance, peak);
        if (!(sum > 0 && Double.isFinite(sum + variance))) throw new AssertionError("Missing solar image");
        if (!REPORT && variance > 40) throw new AssertionError("Pool wall solar variance");
        return sum;
    }

    public static void main(String[] args) {
        if (SAMPLES < 1) throw new IllegalArgumentException();
        NativeBridge.loadOffline();
        try {
            int seed = Integer.getInteger("seed", 13819);
            for (boolean swap : new boolean[] {false, true})
                for (float time : new float[] {-1, 11165.3f, 37.125f}) {
                    double control = measure(swap, true, time, seed += 61, false);
                    double edge = measure(swap, false, time, seed += 61, false);
                    if (!REPORT && Math.abs(edge / control - 1) > .03)
                        throw new AssertionError("Energy changed with the height hint");
                    // MIS must score the same solar proposal at the wall
                    // on the light connection and the ordinary walk.
                    double paired = measure(swap, false, time, seed += 61, true);
                    if (!REPORT && Math.abs(paired / control - 1) > .03)
                        throw new AssertionError("Manifold sampling changed the pool wall energy");
                }
            if (!REPORT) System.out.println("PASS solar transport to the last water column");
        } finally { NativeBridge.offlineClose(); }
    }
}
