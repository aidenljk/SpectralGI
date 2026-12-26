import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

/** Indirect light between two neutral plates. Replay the same frame numbers after
 * closing and recreating the renderer. Only ordinary spectral preview may change. */
public final class LiveSamplingTest {
    static final int W = 96, H = 64, N = W*H;
    static final int LIVE = 1 | 4 | NativeBridge.SPECTRAL_WALK;
    static final int FRAMES = Integer.getInteger("frames", 320);

    static ByteBuffer buffer(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }

    static void plate(ByteBuffer data, float y, float radius, boolean up, int material) {
        for (int i = 0; i < 4; i++)
            data.putFloat(i >= 2 ? radius : -radius).putFloat(y).putFloat((i == 0 || i == 3) == up ? -radius : radius)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        data.putInt(material);
    }

    record Result(double y, double second, byte[] fixed, byte[] sample) {}

    static Result run(int mode) throws Exception {
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1, 1, buffer(4).putInt(0, 0xffbcbcbc));
            ByteBuffer data = buffer(300);
            plate(data, 0, 12, true, 0);
            plate(data, 3, 12, false, 0);
            plate(data, 2.99f, 1.1f, false, 5 | (24 << 8));
            NativeBridge.section(0, 0, 0, data.flip(), 3);
            float[] c = new float[32];
            c[1]=1.6f; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.63f; c[13]=(float)W/H;
            c[15]=1; c[18]=25; c[23]=100; c[27]=1;

            var pixels = buffer(16*N);
            var digest = MessageDigest.getInstance("SHA-256");
            float[] pack = GraphicsProgram.compile("spectralgi 1\nroulette=.38+depth*.02").apply(c);
            for (int flags : new int[] { LIVE | 32, LIVE, 5 }) {
                float[] cam = flags == LIVE ? pack : c;
                for (int i = 0; i < 8; ++i) {
                    NativeBridge.render(0, W, H, cam, flags | mode, 8, 0);
                    NativeBridge.readLinear(pixels.clear());
                    digest.update(pixels);
                }
            }
            byte[] fixed = digest.digest();
            double sum = 0, second = 0;
            for (int i = 0; i < FRAMES; ++i) {
                NativeBridge.render(0, W, H, c, LIVE | mode, 8, 0);
                NativeBridge.readLinear(pixels.clear());
                if (i < 8) digest.update(pixels.duplicate());
                for (int k = 0; k < pixels.capacity(); k += 16) {
                    double y = .2126*pixels.getFloat(k) + .7152*pixels.getFloat(k+4) + .0722*pixels.getFloat(k+8);
                    sum += y;
                    second += y*y;
                }
            }
            double n = (double)N * FRAMES;
            System.out.printf(Locale.ROOT, "mode=%d samples=%.0f Y=%.8f E2=%.7f%n", mode, n, sum/n, second/n);
            if (!(sum/n > .05 && Double.isFinite(second))) throw new AssertionError("Invalid or unlit scene");
            return new Result(sum/n, second/n, fixed, digest.digest());
        } finally {
            NativeBridge.close();
        }
    }

    public static void main(String[] args) throws Exception {
        if (!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalArgumentException("Use SPECTRALGI_READ_SAMPLE=1 for raw pixels");
        Result full = run(0), balanced = run(NativeBridge.SPECTRAL_BALANCED), fast = run(NativeBridge.SPECTRAL_FAST);
        for (Result mode : new Result[] {balanced, fast}) {
            if (!Arrays.equals(mode.fixed, full.fixed)) throw new AssertionError("Reference, custom roulette or RGB changed");
            if (Arrays.equals(mode.sample, full.sample)) throw new AssertionError("Inactive sampling mode");
            if (!(Math.abs(mode.y/full.y - 1) < .01 && mode.second/full.second < 3))
                throw new AssertionError("Energy or variance regression");
        }
        if (Arrays.equals(balanced.sample, fast.sample)) throw new AssertionError("Identical early modes");
        System.out.println("PASS live roulette preserves energy and protected paths");
    }
}
