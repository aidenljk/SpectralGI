import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Sunlight inside a glass rib. Unfolding a total internal reflection
 * preserves the path length, exit cosine and visible disc. Moving the
 * walls changes which parity of the solar image can reach the receiver. */
public final class InternalSunTest {
    static final int W = 48, H = 32, N = W * H;
    static final int SAMPLES = Integer.getInteger("samples", 512);
    static final boolean REPORT = Boolean.getBoolean("reportOnly");
    static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    static void face(ByteBuffer b, int axis, float x, float size, int material, int sign) {
        float[] pos = new float[3];
        for (int i = 0; i < 4; i++) {
            pos[axis] = x;
            pos[(axis + 1) % 3] = (i == 1 || i == 2 ? size : -size);
            pos[(axis + 2) % 3] = (i >= 2 ? size : -size) * sign;
            if (axis != 1) pos[1] = pos[1] > 0 ? 1 : 0;
            for (float v : pos) b.putFloat(v);
            b.putFloat(material == 0 ? .75f : .25f).putFloat(.5f).putInt(-1);
        }
        b.putInt(material);
    }

    // Widths are chosen away from the corners, including the edge
    // of the solar disc. At y=1 the unfolded ray has |x| about .24
    // and |z| about .17 for glass, .28 and .20 for ice.
    static double[] measure(int kind, int mask, int seed) {
        var q = buffer(1000);
        final int stop = 5 | 1 << 18;
        face(q, 1, 0, .018f, 0, 1);
        face(q, 1, 1, 8, kind, 1);
        for (int sign : new int[]{-1, 1}) {
            if ((mask & 1) != 0) {
                face(q, 0, sign * .16f, 8, kind, sign);
                face(q, 0, sign * .164f, 8, stop, -sign);
            }
            if ((mask & 2) != 0) {
                face(q, 2, sign * .105f, 8, kind, sign);
                face(q, 2, sign * .109f, 8, stop, -sign);
            }
        }
        int count = q.position() / 100;
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(2, 1, buffer(8).putInt(0x00ffffff).putInt(0xffa5a5a5).flip());
        NativeBridge.offlineSection(0, 0, 0, q.flip(), count);
        float[] c = new float[32];
        c[1] = .2f; c[4] = -1; c[6] = 1; c[11] = -1;
        c[12] = .014f; c[13] = (float) W / H;
        c[14] = -.35f; c[15] = (float) Math.sqrt(1 - .35 * .35 - .24 * .24); c[16] = .24f;
        c[17] = 1; c[18] = -1; c[23] = 64;
        c = GraphicsProgram.compile("spectralgi 1\nsky=0\n").apply(c);
        // Stop after one receiver and its specular chain. No dispersion
        // or clamping. Use an independent seed for each folded case.
        float[] cfg = {2, 3, 1, 1, 0, 8, 0, 0, 0, 0, 0, 64, 8, 0, 0, .5f,
                0, seed, 0, .05f, .75f, .3f, 0, kind, 0, 0, 0};
        NativeBridge.offlineBegin(W, H, cfg, c, null, true);
        var film = buffer(N * 16);
        var square = buffer(N * 16);
        for (int i = 0; i < SAMPLES; i += 16)
            NativeBridge.offlineRender(Math.min(16, SAMPLES - i), 0, 0, W, H);
        NativeBridge.offlineRead(film, square, null, null, null);
        double[] result = new double[3];
        double sum2 = 0, peak = 0;
        for (int i = 0; i < N; i++) {
            if (film.getFloat(i * 16 + 12) != SAMPLES) throw new AssertionError("Sample count");
            for (int j = 0; j < 3; j++)
                result[j] += film.getFloat(i * 16 + j * 4) / ((double) N * SAMPLES);
            sum2 += square.getFloat(i * 16 + 4) / ((double) N * SAMPLES);
            peak = Math.max(peak, film.getFloat(i * 16 + 4) / SAMPLES);
        }
        double relative = sum2 / (result[1] * result[1]) - 1;
        System.out.printf(Locale.ROOT, "kind %d mask %d RGB %.6f %.6f %.6f relVar %.3f peak %.3f%n",
                kind, mask, result[0], result[1], result[2], relative, peak);
        if (!REPORT && !(result[1] > .01 && relative > 0 && relative < 200))
            throw new AssertionError("Unresolved solar image");
        return result;
    }

    public static void main(String[] args) {
        NativeBridge.loadOffline();
        double worst = 0;
        try {
            for (int kind : new int[]{1, 6}) {
                var direct = measure(kind, 0, 1237);
                for (int mask = 1; mask <= 3; mask++) {
                    var folded = measure(kind, mask, 1237 + mask * 33);
                    for (int j = 0; j < 3; j++)
                        worst = Math.max(worst, Math.abs(folded[j] / direct[j] - 1));
                }
            }
        } finally { NativeBridge.offlineClose(); }
        System.out.printf(Locale.ROOT, "Worst channel difference %.5f%n", worst);
        if (!REPORT) {
            if (!(worst < .055)) throw new AssertionError("Internal reflection changed the energy");
            System.out.println("PASS internally reflected solar images");
        }
    }
}
