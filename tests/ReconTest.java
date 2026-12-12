import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Wavelength reconnection check (copy of SplitTest: the DispersionTest pool, sunlit floor under wavy water), per
 * channel: the FIRST listed integrator is the reference (PT, id 0, gets 2x time), the others run for equal time.
 * Run from a scratch directory (system properties BEFORE the source file, else they are program arguments and ignored):
 *   java ['-Ddisp=true'] ['-Dunder=true'] ['-Dwalls=true'] ['-Dlist=0,7'] ['-Dms=20000'] ['-DsunElev=3.4'] (degrees;
 *   default ~67) ['-Dmerging=1'] (Adaptive: 1 consistent, 0 unbiased) ['-Dclamp=0'] -cp <jar> ReconTest.java
 * Env SPECTRALGI_RECONNECT=0: no reconnection (collapse at the camera's first refraction); SPECTRALGI_ADAPT_KFORCE=n
 * fixes k (with adaptiveForce), SPECTRALGI_WAVE_SPLIT=0: the old collapse everywhere.
 */
public final class ReconTest {
    static final int W = 160, H = 100;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float x, float y, float z) { q.putFloat(x).putFloat(y).putFloat(z).putFloat(0).putFloat(0).putInt(0); }
    static void sheet(ByteBuffer q, float x0, float x1, float y, float z0, float z1, int m) {
        vertex(q, x0, y, z0); vertex(q, x0, y, z1); vertex(q, x1, y, z1); vertex(q, x1, y, z0); q.putInt(m);
    }
    public static void main(String[] a) throws Exception {
        boolean disp = Boolean.getBoolean("disp"), under = Boolean.getBoolean("under");
        int ms = Integer.getInteger("ms", 20000);
        float elev = Float.parseFloat(System.getProperty("sunElev", "-1"));
        int merging = Integer.getInteger("merging", 1);
        NativeBridge.load();
        try {
            ByteBuffer atlas = buffer(12); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            boolean walls = Boolean.getBoolean("walls");
            ByteBuffer q = buffer(300 + (walls ? 4 * 100 : 0));
            sheet(q, -40, 40, 0, -40, 40, 0);       // pool floor
            sheet(q, -40, 40, 2, -40, 40, 3);       // water surface
            if (walls) {                            // closed pool: light can enter only through the surface
                vertex(q, -40, 0, -40); vertex(q, -40, 2.5f, -40); vertex(q, -40, 2.5f, 40); vertex(q, -40, 0, 40); q.putInt(0);
                vertex(q, 40, 0, 40); vertex(q, 40, 2.5f, 40); vertex(q, 40, 2.5f, -40); vertex(q, 40, 0, -40); q.putInt(0);
                vertex(q, 40, 0, -40); vertex(q, 40, 2.5f, -40); vertex(q, -40, 2.5f, -40); vertex(q, -40, 0, -40); q.putInt(0);
                vertex(q, -40, 0, 40); vertex(q, -40, 2.5f, 40); vertex(q, 40, 2.5f, 40); vertex(q, 40, 0, 40); q.putInt(0);
            }
            q.flip();
            float[] c = new float[32]; c[0] = 0; c[1] = under ? 1.4f : 4f; c[3] = 0; c[4] = -.96f; c[5] = -.28f; c[6] = 1; c[9] = 0; c[10] = -.28f; c[11] = .96f;
            c[12] = .5f; c[13] = (float)W / H; c[14] = .35f; c[15] = .92f; c[16] = .17f; c[17] = 1f; c[18] = 10; c[23] = 100;
            if (elev >= 0) {        // sun from the far side (in front of the camera), elevation in degrees
                double e = Math.toRadians(elev), h = Math.cos(e);
                c[14] = (float)(h * .3); c[15] = (float)Math.sin(e); c[16] = (float)(-h * .954);
            }
            if (under) c[19] = 1;
            NativeBridge.offlineAtlas(3, 1, atlas);
            NativeBridge.offlineSection(0, 0, 0, q, walls ? 6 : 2);
            double[] ref = null;
            String[] names = {"PT", "BRANCHED", "BDPT", "VCM", "PPM", "SPPM", "MLT", "ADAPT"};
            for (String spec : (System.getProperty("list", "7")).split(",")) {
                int id = Integer.parseInt(spec.trim());
                float clamp = Float.parseFloat(System.getProperty("clamp", "0"));
                float[] s = {0, 3, 1, 1, 0, 8, 0, disp ? 1 : 0, 0, clamp < 0 ? 0 : 1, 0, 0, 1, 0, .012f, .5f, id == 0 ? 0 : clamp, 7, id, .05f, .75f, .3f, 0, under ? 3 : 0, 0, merging};
                if (id == 0) s[17] = 4789; // independent PT reference
                NativeBridge.offlineBegin(W, H, s, c, null, true);
                long t0 = System.nanoTime(); int it = 0;
                long budget = id == 0 ? 2L * ms : ms;
                while ((System.nanoTime() - t0) / 1e6 < budget) { NativeBridge.offlineRender(id == 0 ? 16 : 1, 0, 0, W, H); ++it; }
                ByteBuffer b = buffer(W * H * 16), sq = buffer(W * H * 16); NativeBridge.offlineRead(b, sq, null, null, null);
                float[] img = new float[W * H * 4], m2 = new float[W * H * 4]; b.asFloatBuffer().get(img); sq.asFloatBuffer().get(m2);
                double[] r = new double[3], e = new double[3]; int n = 0;
                double relMse = 0;
                for (int y = H / 5; y < H - H / 5; y++) for (int x = W / 5; x < W - W / 5; x++, ++n) {
                    int i = 4 * (y * W + x); double cnt = m2[i + 3], w = img[i + 3];
                    if (!(w > 0 && cnt >= 2 && Double.isFinite(w) && Double.isFinite(cnt)))
                        throw new AssertionError(names[id] + ": insufficient samples for variance");
                    double lum = 0, var = 0;
                    for (int k = 0; k < 3; ++k) {
                        double mean = img[i + k] / w; r[k] += mean;
                        if (!Double.isFinite(mean) || !Float.isFinite(m2[i + k]) || m2[i + k] < 0)
                            throw new AssertionError(names[id] + ": invalid image or second moment");
                        double v = Math.max(0, m2[i + k] / cnt - mean * mean) / (cnt - 1);
                        e[k] += v;
                        double yk = k == 0 ? .2126 : k == 1 ? .7152 : .0722; lum += yk * mean; var += yk * v;
                    }
                    relMse += var / Math.max(1e-6, lum * lum);
                }
                for (int k = 0; k < 3; ++k) { r[k] /= n; e[k] = Math.sqrt(e[k]) / n / Math.max(1e-12, r[k]); }
                if (ref == null) ref = r;
                System.out.printf("%-6s %6d it  rgb %.5f %.5f %.5f  ratio %.4f %.4f %.4f  rel.err %.4f %.4f %.4f  pixel relMSE %.5f%n", names[id], it,
                        r[0], r[1], r[2], r[0] / ref[0], r[1] / ref[1], r[2] / ref[2], e[0], e[1], e[2], relMse / n); if (id == 7) System.out.println("  " + NativeBridge.offlineAdaptive());
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
