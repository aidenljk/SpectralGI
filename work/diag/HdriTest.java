import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Snapshot HDRI on the offline instance: GPU and CPU path tracing see the same coloured sky (review 11). */
public final class HdriTest {
    static final int W = 160, H = 108;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float x, float y, float z) { q.putFloat(x).putFloat(y).putFloat(z).putFloat(.75f).putFloat(.5f).putInt(-1); }
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            ByteBuffer atlas = buffer(8); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            ByteBuffer q = buffer(200);
            vertex(q, -40, 0, -40); vertex(q, -40, 0, 40); vertex(q, 40, 0, 40); vertex(q, 40, 0, -40); q.putInt(0);
            vertex(q, -1, 1.5f, -1); vertex(q, -1, 1.5f, 1); vertex(q, 1, 1.5f, 1); vertex(q, 1, 1.5f, -1); q.putInt(0);
            q.flip();
            int hw = 64, hh = 32; float[] sky = new float[hw * hh * 3];
            for (int y = 0; y < hh; ++y) for (int x = 0; x < hw; ++x) {
                int i = 3 * (y * hw + x); boolean up = y < hh / 2, east = x < hw / 2;
                sky[i] = up ? (east ? 2f : .2f) : .3f; sky[i + 1] = up ? .6f : .3f; sky[i + 2] = up ? (east ? .2f : 2.5f) : .3f;
            }
            NativeBridge.offlineAtlas(2, 1, atlas);
            NativeBridge.offlineHdri(hw, hh, sky);
            NativeBridge.offlineSection(0, 0, 0, q, 2);
            float[] c = new float[32]; c[0] = .6f; c[1] = 3f; c[4] = -1; c[6] = 1; c[11] = -1; c[12] = .8f; c[13] = (float)W / H;
            c[14] = .3f; c[15] = .9f; c[16] = .1f; c[17] = 1; c[18] = -1; c[23] = 100; c[29] = 1f; c[30] = 0f;   // C_HDRI_GAIN, C_HDRI_TURN
            float[] s = {0, 3, 1, 1, 0, 8, 0, 0, 0, 1, 0, 0, 1, 0, .012f, .5f, 0, 7, 0, .05f, .75f, .3f, 0, 0, 0};
            NativeBridge.offlineBegin(W, H, s, c, null, true);
            for (int i = 0; i < 64; ++i) NativeBridge.offlineRender(16, 0, 0, W, H);
            ByteBuffer g = buffer(W * H * 16); NativeBridge.offlineRead(g, null, null, null, null);
            ByteBuffer cpu = buffer(W * H * 16);
            NativeBridge.offlineCpuStart(10); Thread.sleep(12000); NativeBridge.offlineCpuStop(); NativeBridge.offlineCpuRead(cpu, null, null, null);
            double[] gs = sum(g), cs = sum(cpu);
            System.out.printf("floor rgb GPU %.4f %.4f %.4f  CPU %.4f %.4f %.4f  CPU/GPU %.4f %.4f %.4f%n",
                    gs[0], gs[1], gs[2], cs[0], cs[1], cs[2], cs[0] / gs[0], cs[1] / gs[1], cs[2] / gs[2]);
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
    static double[] sum(ByteBuffer b) {
        var f = b.asFloatBuffer(); double[] s = new double[3]; int n = 0;
        for (int y = H / 5; y < H - H / 5; ++y) for (int x = W / 5; x < W - W / 5; ++x) {
            int i = 4 * (y * W + x); float c = Math.max(1e-9f, f.get(i + 3));
            for (int k = 0; k < 3; ++k) s[k] += f.get(i + k) / c; ++n;
        }
        for (int k = 0; k < 3; ++k) s[k] /= n;
        return s;
    }
}
