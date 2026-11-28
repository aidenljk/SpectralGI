import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * ReSTIR DI (real-time flag 256) against the 4-candidate RIS it replaces at the primary surface: a night floor lit by
 * 32 small lamps with occluding walls. Reference: mean of many 64-frame RIS snapshots. Reports, per method, the relative
 * RMSE of single 64-frame snapshots against the reference and the ratio of ROI totals (bias).
 * java --enable-native-access=ALL-UNNAMED -cp <jar> RestirCheck.java [-Dsnapshots=8] [-Dgi=true]
 */
public final class RestirCheck {
    static final int W = 320, H = 200;
    static final ByteBuffer linear = ByteBuffer.allocateDirect(W * H * 16).order(ByteOrder.nativeOrder());
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float x, float y, float z, float u) { q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    // axis-aligned quad: p0 + a s + b t; the normal is a x b (front side)
    static void quad(ByteBuffer q, float[] p, float[] a, float[] b, int m, float u) {
        vertex(q, p[0], p[1], p[2], u);
        vertex(q, p[0] + a[0], p[1] + a[1], p[2] + a[2], u);
        vertex(q, p[0] + a[0] + b[0], p[1] + a[1] + b[1], p[2] + a[2] + b[2], u);
        vertex(q, p[0] + b[0], p[1] + b[1], p[2] + b[2], u);
        q.putInt(m);
    }
    static float[] camera() {
        float[] c = new float[24];
        c[0] = 0; c[1] = 9; c[2] = -14;                       // eye
        float[] f = {0, -.55f, .835f}; float n = (float) Math.sqrt(f[1] * f[1] + f[2] * f[2]);
        c[3] = f[0]; c[4] = f[1] / n; c[5] = f[2] / n;        // forward
        c[6] = -1; c[7] = 0; c[8] = 0;                        // right (mirrored like OpticsCheck's cameras)
        c[9] = 0; c[10] = c[5]; c[11] = -c[4];                // up
        c[12] = .7f; c[13] = (float) W / H; c[15] = 1; c[17] = 0; c[18] = -1; c[23] = 100;
        return c;
    }
    static float[] frames(float[] c, int flags, int count) {
        for (int i = 0; i < count; ++i) NativeBridge.render(0, W, H, c, flags, 3, 0);
        NativeBridge.readLinear(linear);
        float[] out = new float[W * H * 4]; linear.asFloatBuffer().get(out);
        return out;
    }
    static void build() {
        NativeBridge.reset();
        ByteBuffer q = buffer(100 * 128);
        int quads = 0;
        quad(q, new float[]{-30, 0, -30}, new float[]{0, 0, 60}, new float[]{60, 0, 0}, 0, .75f); ++quads;   // floor (up)
        // occluding walls (both sides)
        for (int w = 0; w < (Boolean.parseBoolean(System.getProperty("walls", "true")) ? 6 : 0); ++w) {
            float x = -12 + 5 * w;
            quad(q, new float[]{x, 0, -6 + 2 * (w % 3)}, new float[]{0, 2.5f, 0}, new float[]{0, 0, 7}, 0, .75f);
            quad(q, new float[]{x, 0, -6 + 2 * (w % 3)}, new float[]{0, 0, 7}, new float[]{0, 2.5f, 0}, 0, .75f);
            quads += 2;
        }
        // 32 small lamps facing down at 3 m, spread over the floor, power scale varies 4x
        java.util.Random r = new java.util.Random(7);
        for (int i = 0; i < 32; ++i) {
            float x = -18 + 36 * r.nextFloat(), z = -10 + 26 * r.nextFloat(), s = .35f;
            int scale = 40 + r.nextInt(120);
            quad(q, new float[]{x, 3, z}, new float[]{s, 0, 0}, new float[]{0, 0, s}, 5 | (scale << 8), .75f);
            ++quads;
        }
        q.flip(); NativeBridge.section(0, 0, 0, q, quads);
    }
    static double[] roiTotals(float[] a) {
        double[] t = new double[3];
        for (int y = H / 6; y < H - H / 6; ++y) for (int x = W / 6; x < W - W / 6; ++x) for (int ch = 0; ch < 3; ++ch) t[ch] += a[4 * (y * W + x) + ch];
        return t;
    }
    // robust: sum |a - ref| / sum ref over the ROI (green), not dominated by single bright pixels
    static double relL1(float[] a, float[] ref) {
        double d = 0, s = 0;
        for (int y = H / 6; y < H - H / 6; ++y) for (int x = W / 6; x < W - W / 6; ++x) { int i = 4 * (y * W + x) + 1; d += Math.abs(a[i] - ref[i]); s += ref[i]; }
        return d / s;
    }
    static double relRmse(float[] a, float[] ref) {
        double num = 0, den = 0, mean = 0; int n = 0;
        for (int y = H / 6; y < H - H / 6; ++y) for (int x = W / 6; x < W - W / 6; ++x) { mean += ref[4 * (y * W + x) + 1]; ++n; }
        mean /= n;
        for (int y = H / 6; y < H - H / 6; ++y) for (int x = W / 6; x < W - W / 6; ++x) {
            int i = 4 * (y * W + x) + 1;
            double d = a[i] - ref[i], r = ref[i];
            num += d * d / (r * r + (.05 * mean) * (.05 * mean));
        }
        return Math.sqrt(num / n);
    }
    static float[] one(float[] c, int flags) {
        NativeBridge.render(0, W, H, c, flags, 3, 0);
        NativeBridge.readLinear(linear);
        float[] out = new float[W * H * 4]; linear.asFloatBuffer().get(out);
        return out;
    }
    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        if (System.getenv("SPECTRALGI_READ_SAMPLE") != null) { perFrame(); return; }
        int snaps = Integer.getInteger("snapshots", 8);
        int gi = Boolean.getBoolean("gi") ? 1 : 0;
        NativeBridge.load();
        try {
            ByteBuffer white = buffer(8); white.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2, 1, white);
            float[] c = camera();
            // reference: many RIS snapshots (scene rebuilt between them: a fresh temporal history)
            float[] ref = new float[W * H * 4];
            int refSnaps = 4 * snaps;
            for (int s = 0; s < refSnaps; ++s) {
                build();
                float[] one = frames(c, gi, 64);
                for (int i = 0; i < ref.length; ++i) ref[i] += one[i] / refSnaps;
            }
            double[] refT = roiTotals(ref);
            for (int method = 0; method < 2; ++method) {
                int flags = gi | (method == 1 ? 256 : 0);
                double rm = 0; double[] tot = new double[3];
                float[] mean = new float[W * H * 4];
                long t0 = System.nanoTime();
                for (int s = 0; s < snaps; ++s) {
                    build();
                    float[] one = frames(c, flags, 64);
                    rm += relRmse(one, ref) / snaps;
                    for (int i = 0; i < mean.length; ++i) mean[i] += one[i] / snaps;
                }
                double ms = (System.nanoTime() - t0) * 1e-6 / (snaps * 64.0);
                double[] t = roiTotals(mean);
                System.out.printf("%s: relative RMSE of a 64-frame snapshot %.4f; ROI totals / reference r %.4f g %.4f b %.4f; %.2f ms/frame (wall)%n",
                        method == 0 ? "RIS (4 candidates)" : "ReSTIR DI", rm, t[0] / refT[0], t[1] / refT[1], t[2] / refT[2], ms);
            }
        } finally { NativeBridge.close(); }
    }
    // With SPECTRALGI_READ_SAMPLE=1 readLinear returns each frame's raw radiance (no history): the per-frame noise the
    // reconstruction (DLSS-RR) receives. Reference: mean of many independent raw RIS frames.
    static void perFrame() {
        int refFrames = Integer.getInteger("refFrames", 3000), frames = Integer.getInteger("frames", 600);
        int gi = Boolean.getBoolean("gi") ? 1 : 0;
        NativeBridge.load();
        try {
            ByteBuffer white = buffer(8); white.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2, 1, white);
            float[] c = camera();
            build();
            float[] ref = new float[W * H * 4];
            for (int f = 0; f < refFrames; ++f) { float[] o = one(c, gi); for (int i = 0; i < ref.length; ++i) ref[i] += o[i] / refFrames; }
            double[] refT = roiTotals(ref);
            for (int method = 0; method < 2; ++method) {
                int flags = gi | (method == 1 ? 256 : 0);
                build();
                float[] mean = new float[W * H * 4]; double rm = 0; int n = 0;
                long t0 = 0;
                for (int f = 0; f < frames; ++f) {
                    if (f == 32) t0 = System.nanoTime();
                    float[] o = one(c, flags);
                    if (f < 32) continue;                     // ReSTIR: let the temporal reservoirs fill
                    rm += relL1(o, ref); ++n;
                    for (int i = 0; i < mean.length; ++i) mean[i] += o[i];
                }
                for (int i = 0; i < mean.length; ++i) mean[i] /= n;
                double ms = (System.nanoTime() - t0) * 1e-6 / n;
                double[] t = roiTotals(mean);
                System.out.printf("%s: per-frame relative L1 error %.4f; mean of %d frames / reference r %.4f g %.4f b %.4f; %.2f ms/frame (wall, incl. readback)%n",
                        method == 0 ? "RIS (4 candidates)" : "ReSTIR DI", rm / n, n, t[0] / refT[0], t[1] / refT[1], t[2] / refT[2], ms);
            }
        } finally { NativeBridge.close(); }
    }
}
