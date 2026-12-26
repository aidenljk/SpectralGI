import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A bounce cap still permits straight visibility, including through filters.
 * A new volume collision, like a new opaque vertex, must stop the terminal ray. */
public final class TerminalSegmentTest {
    static final int W = 96, H = 64, N = W * H, SPP = 192;
    static final float TAU = 1.55f;
    static final int WHITE_LAMP = 5 | 1 << 18 | 9 << 19;

    static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    static void plane(ByteBuffer q, float height, float size, boolean up, int material) {
        for (int i = 0; i < 4; ++i) {
            float x = i < 2 ? -size : size, z = i == 0 || i == 3 ? -size : size;
            q.putFloat(up ? x : z).putFloat(height).putFloat(up ? z : x)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        q.putInt(material);
    }

    static void scene(boolean floor, boolean lamp) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1, 1, buffer(4).putInt(0, -1));
        NativeBridge.offlineHdri(1, 1, lamp ? new float[3] : new float[]{1, 1, 1});
        var q = buffer(300);
        if (floor) {
            plane(q, 0, 10, true, 0);
            plane(q, 2.5f, 128, false, 7);
            plane(q, 2.75f, 128, false, 7);
        } else {
            // A tiny quad beyond the fog keeps the acceleration structure nonempty.
            plane(q, 1024, .01f, false, 0);
        }
        // Keep the optical radius finite even if a regression ignores the cap.
        if (lamp) plane(q, 32, 48, false, WHITE_LAMP);
        NativeBridge.offlineSection(0, 0, 0, q.flip(), q.remaining() / 100);
    }

    static double render(float density, int depth, int diagnostic, boolean strict) {
        float[] c = new float[32];
        c[1] = 2; c[4] = -1; c[6] = 1; c[11] = -1; c[12] = .15f; c[13] = (float) W / H;
        c[15] = -1; c[17] = 1; c[18] = -1; c[23] = 100; c[29] = 1 / .97f;
        float[] config = {depth, 4, 1, 1, 0, 0, 0, 0, 1, strict ? 1 : 0,
                density, 1000, 1, 0, .012f, .5f, diagnostic, 119, 0, .1f, .75f, .3f};
        NativeBridge.offlineBegin(W, H, config, c, null, true);
        for (int i = 0; i < SPP; i += 8) NativeBridge.offlineRender(8, 0, 0, W, H);
        var bytes = buffer(N * 16);
        NativeBridge.offlineRead(bytes, null, null, null, null);
        var values = bytes.asFloatBuffer();
        double total = 0;
        for (int i = 0; i < N; i++) {
            if (values.get(i * 4 + 3) != SPP) throw new AssertionError("incomplete samples");
            total += values.get(i * 4 + 1);
        }
        return total / (N * SPP);
    }

    // Camera at the centre of a conservative sphere in a constant environment.
    // Direct survival plus the integral of the first collision density times
    // survival along the new isotropically distributed direction.
    static double oneBounce(double tau) {
        int n = 1024;
        double sum = 0;
        for (int i = 0; i < n; i++) {
            double r = (i + .5) / n;
            for (int j = 0; j < n; j++) {
                double b = r * (2 * (j + .5) / n - 1);
                double travel = Math.sqrt(1 - r * r + b * b) - b;
                sum += Math.exp(-tau * (r + travel));
            }
        }
        return Math.exp(-tau) + tau * sum / (n * n);
    }

    static boolean compare(String label, double value, double target, double tolerance) {
        System.out.printf(Locale.ROOT, "%s %.6f expected %.6f ratio %.6f%n", label, value, target, value / target);
        return target > 0 && Math.abs(value / target - 1) < tolerance;
    }

    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            scene(false, false);
            double clear = render(0, 1, 0, false);
            boolean ok = compare("Single scattering", render(TAU / 512, 1, 0, false),
                    oneBounce(TAU) * clear, .012);
            ok &= compare("Strict multiple scattering", render(TAU / 512, 1, 0, true), clear, .012);
            scene(true, false);
            double filters = render(0, 1, -2, false);
            ok &= compare("Filter chain BSDF", render(0, 1, -1, false), filters, .018);
            ok &= compare("Filter chain MIS", render(0, 1, 0, false), filters, .018);
            scene(false, true);
            double phase = render(.008f, 1, -1, false);
            ok &= compare("Lamp light sampling", render(.008f, 1, -2, false), phase, .024);
            ok &= compare("Lamp three-way MIS", render(.008f, 1, 0, false), phase, .024);
            if (!ok) throw new AssertionError("terminal path mismatch");
            System.out.println("PASS terminal volume, filters, emission and strict depth");
        } finally {
            NativeBridge.offlineClose();
        }
    }
}
