import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Whole-image and ROI totals of PT against one integrator (default MLT) in the DispersionTest pool.
 * -Dnowater=true drops the water sheet, -Dunder=true puts the camera under water, -Did=6, -Dms=20000.
 */
public final class MltCheck {
    static final int W = 120, H = 84;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float x, float y, float z) { q.putFloat(x).putFloat(y).putFloat(z).putFloat(.5f).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q, float x0, float x1, float y, float z0, float z1, int m) {
        vertex(q, x0, y, z0); vertex(q, x0, y, z1); vertex(q, x1, y, z1); vertex(q, x1, y, z0); q.putInt(m);
    }
    public static void main(String[] a) throws Exception {
        boolean under = Boolean.getBoolean("under"), nowater = Boolean.getBoolean("nowater");
        int ms = Integer.getInteger("ms", 20000), id = Integer.getInteger("id", 6);
        NativeBridge.load();
        try {
            ByteBuffer atlas = buffer(12); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            ByteBuffer q = buffer(300);
            sheet(q, -40, 40, 0, -40, 40, 0);
            if (!nowater) sheet(q, -40, 40, 2, -40, 40, 3);
            q.flip();
            float[] c = new float[32]; c[0] = 0; c[1] = under ? 1.4f : 4f; c[3] = 0; c[4] = -.96f; c[5] = -.28f; c[6] = 1; c[9] = 0; c[10] = -.28f; c[11] = .96f;
            c[12] = .5f; c[13] = (float)W / H; c[14] = .35f; c[15] = .92f; c[16] = .17f; c[17] = 1f; c[18] = 10; c[23] = 100;
            if (under) c[19] = 1;
            NativeBridge.offlineAtlas(3, 1, atlas);
            NativeBridge.offlineSection(0, 0, 0, q, nowater ? 1 : 2);
            for (int pass = 0; pass < 2; ++pass) { int k = pass == 0 ? 0 : id;
                float clamp = pass == 0 ? 0 : Float.parseFloat(System.getProperty("clamp", "0"));
                float[] s = {0, 3, 1, 1, 0, 8, 0, 0, 0, clamp != 0 ? 0 : 1, 0, 0, 1, 0, Float.parseFloat(System.getProperty("turb",".012")), .5f, clamp, 7, k, .05f, .75f, Float.parseFloat(System.getProperty("large",".3")), 0, under ? 3 : 0, 0};
                NativeBridge.offlineBegin(W, H, s, c, null, true);
                long t0 = System.nanoTime(); int it = 0;
                boolean cpu = pass == 1 && Boolean.getBoolean("cpu");
                ByteBuffer b = buffer(W * H * 16);
                if (cpu) {
                    NativeBridge.offlineCpuStart(Math.max(1, Runtime.getRuntime().availableProcessors() - 2));
                    Thread.sleep(ms); NativeBridge.offlineCpuStop();
                    ByteBuffer sq0 = buffer(W * H * 16); NativeBridge.offlineCpuRead(b, sq0, null, null); it = NativeBridge.offlineCpuPasses();
                } else {
                    while ((System.nanoTime() - t0) / 1e6 < ms) { NativeBridge.offlineRender(k == 0 ? 16 : 1, 0, 0, W, H); ++it; }
                    NativeBridge.offlineRead(b, null, null, null, null);
                }
                float[] img = new float[W * H * 4]; b.asFloatBuffer().get(img);
                double[] all = new double[3], roi = new double[3]; int nr = 0;
                for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
                    int i = 4 * (y * W + x); float cnt = Math.max(1e-9f, img[i + 3]);
                    boolean in = y >= H / 5 && y < H - H / 5 && x >= W / 5 && x < W - W / 5;
                    for (int ch = 0; ch < 3; ++ch) { all[ch] += img[i + ch] / cnt; if (in) roi[ch] += img[i + ch] / cnt; }
                    if (in) ++nr;
                }
                for (int gy = 0; gy < 6; ++gy) { StringBuilder sb = new StringBuilder("   "); for (int gx = 0; gx < 8; ++gx) { double g = 0; for (int y = gy * H / 6; y < (gy + 1) * H / 6; ++y) for (int x = gx * W / 8; x < (gx + 1) * W / 8; ++x) { int i = 4 * (y * W + x); g += img[i + 1] / Math.max(1e-9f, img[i + 3]); } sb.append(String.format(" %7.3f", g / ((H / 6) * (W / 8)))); } System.out.println(sb); }
                System.out.printf("id %d  %6d it  image mean %.4f %.4f %.4f  roi mean %.4f %.4f %.4f%n", k, it,
                        all[0] / (W * H), all[1] / (W * H), all[2] / (W * H), roi[0] / nr, roi[1] / nr, roi[2] / nr);
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
