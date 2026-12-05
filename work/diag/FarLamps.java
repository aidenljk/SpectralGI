import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * Far lamps in the real-time renderer: a night floor with 9 small lamps ~100 blocks from the camera (beyond the old
 * 48-block light table and the +-64-block light grid). Per-frame raw radiance (SPECTRALGI_READ_SAMPLE=1): the mean of
 * many frames per 4x4 region (compare two jars for bias: the old one reaches these lamps by BSDF hits only) and the
 * per-frame relative L1 error against the run's own long mean.
 * java --enable-native-access=ALL-UNNAMED -cp <jar> FarLamps.java ['-Dframes=3000'] ['-Dflags=257'] ['-Dbounces=3']
 */
public final class FarLamps {
    static final int W = 320, H = 200;
    static final ByteBuffer linear = ByteBuffer.allocateDirect(W * H * 16).order(ByteOrder.nativeOrder());
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float x, float y, float z, float u) { q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static int quads;
    static void quad(ByteBuffer q, float[] p, float[] a, float[] b, int m, float u) {
        vertex(q, p[0], p[1], p[2], u);
        vertex(q, p[0] + a[0], p[1] + a[1], p[2] + a[2], u);
        vertex(q, p[0] + a[0] + b[0], p[1] + a[1] + b[1], p[2] + a[2] + b[2], u);
        vertex(q, p[0] + b[0], p[1] + b[1], p[2] + b[2], u);
        q.putInt(m); ++quads;
    }
    static float[] camera() {
        float[] c = new float[24];
        c[0] = 0; c[1] = 8; c[2] = 0;
        float fx = 0, fy = -.07f, fz = 1;
        float n = (float) Math.sqrt(fx * fx + fy * fy + fz * fz); fx /= n; fy /= n; fz /= n;
        c[3] = fx; c[4] = fy; c[5] = fz;
        float rx = fz, rz = -fx; float rn = (float) Math.sqrt(rx * rx + rz * rz); rx /= rn; rz /= rn;
        c[6] = -rx; c[7] = 0; c[8] = -rz;
        c[9] = fy * c[8] - fz * c[7]; c[10] = fz * c[6] - fx * c[8]; c[11] = fx * c[7] - fy * c[6];
        if (c[10] < 0) { c[9] = -c[9]; c[10] = -c[10]; c[11] = -c[11]; }
        c[12] = .25f; c[13] = (float) W / H;          // narrow view onto the far lamps
        c[15] = 1; c[17] = 0; c[18] = -1;              // night, no sun
        c[23] = 400;                                   // coverage radius: no fade on the geometry in either jar's rule
        return c;
    }
    static void build() {
        NativeBridge.reset();
        NativeBridge.origin(0, 0);
        ByteBuffer q = buffer(64 * 128);
        quads = 0;
        quad(q, new float[]{-60, 0, 20}, new float[]{0, 0, 140}, new float[]{120, 0, 0}, 0, .75f);       // floor (up)
        // a wall behind the lamps (faces -z) and low blocks between them
        quad(q, new float[]{-60, 0, 112}, new float[]{0, 6, 0}, new float[]{120, 0, 0}, 0, .75f);
        for (int i = 0; i < 3; ++i) for (int j = 0; j < 3; ++j) {
            float x = -8 + 8 * i, z = 92 + 7 * j;
            quad(q, new float[]{x, 1.5f, z}, new float[]{.5f, 0, 0}, new float[]{0, 0, .5f}, 5 | (160 << 8), .75f);   // lamp faces down
            quad(q, new float[]{x + 2, 0, z + 2}, new float[]{0, 1, 0}, new float[]{1, 0, 0}, 0, .75f);              // block -z face
        }
        q.flip(); NativeBridge.section(0, 0, 0, q, quads);
    }
    static float[] one(float[] c, int flags, int bounces) {
        NativeBridge.render(0, W, H, c, flags, bounces, 0);
        NativeBridge.readLinear(linear);
        float[] out = new float[W * H * 4]; linear.asFloatBuffer().get(out);
        return out;
    }
    static double[] totals(float[] a, int x0, int y0, int x1, int y1) {
        double[] t = new double[3];
        for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x) for (int ch = 0; ch < 3; ++ch) t[ch] += a[4 * (y * W + x) + ch];
        return t;
    }
    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        if (System.getenv("SPECTRALGI_READ_SAMPLE") == null) { System.out.println("set SPECTRALGI_READ_SAMPLE=1"); return; }
        int frames = Integer.getInteger("frames", 3000), flags = Integer.getInteger("flags", 1 | 256), bounces = Integer.getInteger("bounces", 3);
        NativeBridge.load();
        try {
            try { NativeBridge.class.getMethod("tiers", float.class, int.class, float.class, float.class).invoke(null, 0f, 3, 16f, 128f); } catch (ReflectiveOperationException old) {}
            ByteBuffer white = buffer(8); white.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2, 1, white);
            build();
            float[] c = camera();
            float[][] kept = new float[frames][];
            float[] mean = new float[W * H * 4];
            long t0 = 0;
            for (int f = 0; f < frames + 32; ++f) {
                if (f == 32) t0 = System.nanoTime();
                float[] o = one(c, flags, bounces);
                if (f < 32) continue;
                for (int i = 0; i < mean.length; ++i) mean[i] += o[i] / frames;
                if (f - 32 < 200) kept[f - 32] = o;
            }
            double ms = (System.nanoTime() - t0) * 1e-6 / frames;
            double l1 = 0; int n = 0;
            for (float[] o : kept) {
                if (o == null) continue;
                double d = 0, s = 0;
                // the lamp-lit middle band of the image (rows H/4 .. 3H/4)
                for (int i = 4 * W * (H / 4); i < 4 * W * (3 * H / 4); ++i) if ((i & 3) != 3) { d += Math.abs(o[i] - mean[i]); s += mean[i]; }
                l1 += d / s; ++n;
            }
            double[] t = totals(mean, 0, 0, W, H);
            System.out.printf("flags %d: per-frame rel. L1 (vs own mean) %.4f; image total r %.5g g %.5g b %.5g; %.2f ms/frame%n",
                    flags, l1 / n, t[0], t[1], t[2], ms);
            for (int ry = 0; ry < 4; ++ry) {
                StringBuilder line = new StringBuilder("   ");
                for (int rx = 0; rx < 4; ++rx) {
                    double[] r = totals(mean, rx * W / 4, ry * H / 4, (rx + 1) * W / 4, (ry + 1) * H / 4);
                    line.append(String.format("%11.5g", r[0] + r[1] + r[2]));
                }
                System.out.println(line);
            }
        } finally { NativeBridge.close(); }
    }
}
