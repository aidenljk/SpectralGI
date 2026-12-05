import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Controlled integrator comparison for sunlight through wavy water onto a pool floor (the MneeTest scene), per channel,
 * with or without water dispersion: plain PT (no manifold) as the reference, then the listed integrators for equal time.
 * Run from a scratch directory: java -cp <jar> DispersionTest.java ['-Ddisp=true'] ['-Dunder=true'] ['-Dlist=2,3'] ['-Dms=60000']
 */
public final class DispersionTest {
    static final int W = 120, H = 84;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float x, float y, float z) { q.putFloat(x).putFloat(y).putFloat(z).putFloat(.5f).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q, float x0, float x1, float y, float z0, float z1, int m) {
        vertex(q, x0, y, z0); vertex(q, x0, y, z1); vertex(q, x1, y, z1); vertex(q, x1, y, z0); q.putInt(m);
    }
    static double[] roi(float[] img) {
        double[] s = new double[3]; int n = 0;
        for (int y = H / 5; y < H - H / 5; y++) for (int x = W / 5; x < W - W / 5; x++) {
            int i = 4 * (y * W + x); float c = Math.max(1e-9f, img[i + 3]);
            for (int k = 0; k < 3; ++k) s[k] += img[i + k] / c; ++n;
        }
        for (int k = 0; k < 3; ++k) s[k] /= n;
        return s;
    }
    public static void main(String[] a) throws Exception {
        boolean disp = Boolean.getBoolean("disp"), under = Boolean.getBoolean("under");
        int ms = Integer.getInteger("ms", 60000);
        NativeBridge.load();
        try {
            ByteBuffer atlas = buffer(12); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            ByteBuffer q = buffer(300);
            sheet(q, -40, 40, 0, -40, 40, 0);       // pool floor
            sheet(q, -40, 40, 2, -40, 40, 3);       // water surface
            q.flip();
            float[] c = new float[32]; c[0] = 0; c[1] = under ? 1.4f : 4f; c[3] = 0; c[4] = -.96f; c[5] = -.28f; c[6] = 1; c[9] = 0; c[10] = -.28f; c[11] = .96f;
            c[12] = .5f; c[13] = (float)W / H; c[14] = .35f; c[15] = .92f; c[16] = .17f; c[17] = 1f; c[18] = 10; c[23] = 100;
            if (under) c[19] = 1;
            NativeBridge.offlineAtlas(3, 1, atlas);
            NativeBridge.offlineSection(0, 0, 0, q, 2);
            double[] ref = null;
            String[] names = {"PT", "BRANCHED", "BDPT", "VCM", "PPM", "SPPM", "MLT"};
            for (String spec : ("0," + System.getProperty("list", "2,3")).split(",")) {
                int id = Integer.parseInt(spec.trim());
                float[] s = {0, 3, 1, 1, 0, 8, 0, disp ? 1 : 0, 0, 1, 0, 0, 1, 0, .012f, .5f, 0, 7, id, .05f, .75f, .3f, 0, under ? 3 : 0, 0};
                NativeBridge.offlineBegin(W, H, s, c, null, true);
                long t0 = System.nanoTime(); int it = 0;
                long budget = id == 0 ? 2L * ms : ms;
                while ((System.nanoTime() - t0) / 1e6 < budget) { NativeBridge.offlineRender(id == 0 ? 16 : 1, 0, 0, W, H); ++it; }
                ByteBuffer b = buffer(W * H * 16), sq = buffer(W * H * 16); NativeBridge.offlineRead(b, sq, null, null, null);
                float[] img = new float[W * H * 4], m2 = new float[W * H * 4]; b.asFloatBuffer().get(img); sq.asFloatBuffer().get(m2);
                double[] r = roi(img), e = new double[3]; int n = 0;
                for (int y = H / 5; y < H - H / 5; y++) for (int x = W / 5; x < W - W / 5; x++, ++n) {
                    int i = 4 * (y * W + x); double cnt = Math.max(1, m2[i + 3]);
                    for (int k = 0; k < 3; ++k) { double mean = img[i + k] / Math.max(1e-9f, img[i + 3]); e[k] += Math.max(0, m2[i + k] / cnt - mean * mean) / Math.max(1, cnt - 1); }
                }
                for (int k = 0; k < 3; ++k) e[k] = Math.sqrt(e[k]) / n / Math.max(1e-12, r[k]);     // relative std error of the ROI mean (pixels independent)
                if (ref == null) ref = r;
                System.out.printf("%-5s %6d it  rgb %.4f %.4f %.4f  ratio %.4f %.4f %.4f  rel.err %.4f %.4f %.4f%n", names[id], it, r[0], r[1], r[2], r[0] / ref[0], r[1] / ref[1], r[2] / ref[2], e[0], e[1], e[2]);
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
