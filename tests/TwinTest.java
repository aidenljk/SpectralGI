import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Reference-free equal-time noise of an integrator: two runs with different seeds, E[(X1 - X2)^2] / 2 = the variance
 * of one run per pixel (every correlation inside a run included, nothing estimated by the integrator itself), relative
 * to the pixel's squared luminance; plus the ROI means per channel. Scene: the SplitTest pool (sunlit floor under wavy water).
 * Run from a scratch directory: java -cp <jar> TwinTest.java ['-Dlist=3,7'] ['-Dms=15000'] ['-Ddisp=true'] ['-Dunder=true']
 *   ['-DsunElev=30'] ['-Dmerging=1'] ['-Dvol=true'] (haze + water scattering)
 */
public final class TwinTest {
    static final int W = 160, H = 100;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float x, float y, float z) { q.putFloat(x).putFloat(y).putFloat(z).putFloat(0).putFloat(0).putInt(0); }
    static void sheet(ByteBuffer q, float x0, float x1, float y, float z0, float z1, int m) {
        vertex(q, x0, y, z0); vertex(q, x0, y, z1); vertex(q, x1, y, z1); vertex(q, x1, y, z0); q.putInt(m);
    }
    static float[] run(int id, int seed, boolean disp, boolean under, boolean vol, int merging, float[] c, int ms) {
        float[] s = {0, 3, 1, 1, 0, 8, 0, disp ? 1 : 0, vol ? 1 : 0, 1, 0, 0, 1, 0, .012f, .5f, 0, seed, id, .05f, .75f, .3f, 0, under ? 3 : 0, 0, merging};
        NativeBridge.offlineBegin(W, H, s, c, null, true);
        long t0 = System.nanoTime();
        while ((System.nanoTime() - t0) / 1e6 < ms) NativeBridge.offlineRender(id == 0 ? 16 : 1, 0, 0, W, H);
        ByteBuffer b = buffer(W * H * 16), sq = buffer(W * H * 16); NativeBridge.offlineRead(b, sq, null, null, null);
        float[] img = new float[W * H * 4]; b.asFloatBuffer().get(img);
        float[] rgb = new float[W * H * 3];
        for (int i = 0; i < W * H; ++i) { float w = Math.max(1e-9f, img[4 * i + 3]); for (int k = 0; k < 3; ++k) rgb[3 * i + k] = img[4 * i + k] / w; }
        return rgb;
    }
    public static void main(String[] a) throws Exception {
        boolean disp = Boolean.getBoolean("disp"), under = Boolean.getBoolean("under"), vol = Boolean.getBoolean("vol");
        int ms = Integer.getInteger("ms", 15000), merging = Integer.getInteger("merging", 1);
        float elev = Float.parseFloat(System.getProperty("sunElev", "-1"));
        NativeBridge.load();
        try {
            ByteBuffer atlas = buffer(12); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            ByteBuffer q = buffer(300);
            sheet(q, -40, 40, 0, -40, 40, 0);
            sheet(q, -40, 40, 2, -40, 40, 3);
            q.flip();
            float[] c = new float[32]; c[0] = 0; c[1] = under ? 1.4f : 4f; c[3] = 0; c[4] = -.96f; c[5] = -.28f; c[6] = 1; c[9] = 0; c[10] = -.28f; c[11] = .96f;
            c[12] = .5f; c[13] = (float)W / H; c[14] = .35f; c[15] = .92f; c[16] = .17f; c[17] = 1f; c[18] = 10; c[23] = 100;
            if (vol) c[31] = .004f;
            if (elev >= 0) { double e = Math.toRadians(elev), h = Math.cos(e); c[14] = (float)(h * .3); c[15] = (float)Math.sin(e); c[16] = (float)(-h * .954); }
            if (under) c[19] = 1;
            NativeBridge.offlineAtlas(3, 1, atlas);
            NativeBridge.offlineSection(0, 0, 0, q, 2);
            String[] names = {"PT", "BRANCHED", "BDPT", "VCM", "PPM", "SPPM", "MLT", "ADAPT"};
            for (String spec : System.getProperty("list", "3,7").split(",")) {
                int id = Integer.parseInt(spec.trim());
                float[] x1 = run(id, 7, disp, under, vol, merging, c, ms), x2 = run(id, 1009, disp, under, vol, merging, c, ms);
                double[] mean = new double[3]; double rel = 0, relC = 0; int n = 0;
                double[] err = new double[W * H];
                for (int y = H / 5; y < H - H / 5; y++) for (int x = W / 5; x < W - W / 5; x++, ++n) {
                    int i = y * W + x; double lum = 0, v = 0, d2c = 0;
                    for (int k = 0; k < 3; ++k) {
                        double m = .5 * (x1[3 * i + k] + x2[3 * i + k]), d = x1[3 * i + k] - x2[3 * i + k];
                        mean[k] += m; double yk = k == 0 ? .2126 : k == 1 ? .7152 : .0722; lum += yk * m; v += yk * d * d * .5;
                        d2c += d * d * .5 / 3;
                    }
                    double r = v / Math.max(1e-8, lum * lum); rel += r; relC += Math.min(r, 1.0); err[i] = r;
                }
                for (int k = 0; k < 3; ++k) mean[k] /= n;
                java.util.Arrays.sort(err);
                System.out.printf("%-6s twin relMSE %.5f (clamped %.5f, median pixel %.5f)  ROI rgb %.4f %.4f %.4f%n", names[id], rel / n, relC / n,
                        err[err.length - n / 2], mean[0], mean[1], mean[2]);
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
