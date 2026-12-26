import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** An indoor lamp, skylight, and a doorway between them. Test independent
 * strategies before measuring variance. The roof occludes a second lamp
 * field that dominates the global power table. */
public final class LocalLightingTest {
    static final int W = 112, H = 64, N = W * H;
    static final int LIGHT = 5 | 1 << 18;
    static final int TRIALS = Integer.getInteger("samples", 192);
    static final boolean REPORT = Boolean.getBoolean("reportOnly");
    static ByteBuffer storage(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static void rect(ByteBuffer q, float x, float y, float z, float dx, float dz, int material, boolean up) {
        for (int i = 0; i < 4; ++i) {
            float u = i < 2 ? -1 : 1, v = i == 0 || i == 3 ? -1 : 1;
            q.putFloat(x + dx * (up ? u : v)).putFloat(y).putFloat(z + dz * (up ? v : u))
                    .putFloat(.5f).putFloat(.5f).putInt(0x00ffffff);
        }
        q.putInt(material);
    }

    enum Set { ROOM, DOOR, OUTSIDE }
    static void install(Set s) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1, 1, storage(4).putInt(0, 0xffb0b0b0));
        NativeBridge.offlineHdri(1, 1, s == Set.ROOM ? new float[3] : new float[]{1, 1, 1});
        var q = storage(100 * 260);
        rect(q, 0, 0, 0, 20, 20, 0, true);
        if (s != Set.OUTSIDE) {
            rect(q, -2, 5, 0, 1.55f, 1.5f, LIGHT | 64 << 19, false);
            float edge = s == Set.ROOM ? 40 : 0;
            rect(q, edge - 40, 6, 0, 40, 40, LIGHT, false);
        }
        // An array of distant downward lights with a black baffle.
        rect(q, -48, 8, 0, 14, 14, LIGHT, true);
        for (int i = 0; i < 256; ++i)
            rect(q, -56 + i % 16, 9, -8 + i / 16, .48f, .48f, LIGHT | 48 << 19, false);
        q.flip();
        NativeBridge.offlineSection(0, 0, 0, q, q.remaining() / 100);
    }

    record Result(double mean, double variance, double[] strips) {}
    static Result render(Set scene, int diagnostic, String source, boolean cpu, boolean fog) throws Exception {
        int count = cpu ? 48 : TRIALS;
        float[] c = new float[32];
        c[1] = 3; c[4] = -1; c[6] = 1; c[11] = -1; c[12] = .72f; c[13] = (float) W / H;
        c[15] = -1; c[17] = 1; c[18] = -1; c[23] = 80; c[29] = 1 / .97f;
        if (!source.isEmpty()) c = GraphicsProgram.compile("spectralgi 1\nlights = " + source).apply(c);
        float[] settings = {1, 4, 1, 1, 0, 0, 0, 0, fog ? 1 : 0, 0,
                fog ? .11f : 0, 3, 3, .32f, .012f, .5f, diagnostic, 1975, 0, .05f, .75f, .3f};
        NativeBridge.offlineBegin(W, H, settings, c, null, true);
        var film = storage(16 * N);
        var sq = storage(16 * N);
        if (cpu) {
            NativeBridge.offlineCpuSchedule(0, count);
            NativeBridge.offlineCpuStart(6);
            try {
                long end = System.nanoTime() + 45_000_000_000L;
                while (NativeBridge.offlineCpuPasses() < count && System.nanoTime() < end) Thread.sleep(15);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film, sq, null, null);
        } else {
            for (int i = 0; i < count; i += 8) NativeBridge.offlineRender(Math.min(8, count - i), 0, 0, W, H);
            NativeBridge.offlineRead(film, sq, null, null, null);
        }
        double avg = 0, variance = 0;
        double[] strips = new double[4];
        for (int i = 0; i < N; i++) {
            if (film.getFloat(16 * i + 12) != count) throw new AssertionError("sample count");
            double y = film.getFloat(16 * i + 4) / (double) count;
            avg += y / N;
            strips[(i % W) * 4 / W] += 4 * y / N;
            variance += (sq.getFloat(16 * i + 4) / count - y * y) / N;
        }
        System.out.printf(Locale.ROOT, "%-7s %s fog %b strategy %2d pack %-17s mean %.7g variance %.7g%n",
                scene, cpu ? "CPU" : "GPU", fog, diagnostic, source, avg, variance);
        if (!(avg > 0 && variance > 0 && Double.isFinite(variance))) throw new AssertionError("invalid moments");
        return new Result(avg, variance, strips);
    }
    static void agree(Result a, Result b, double tolerance) {
        for (int i = 0; i < a.strips.length; i++) {
            double ratio = b.strips[i] / a.strips[i];
            System.out.printf(Locale.ROOT, " %.5f", ratio);
            if (!REPORT && !(Math.abs(ratio - 1) < tolerance))
                throw new AssertionError("mismatch in strip " + i + " ratio " + ratio);
        }
        System.out.println();
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            for (Set s : Set.values()) {
                install(s);
                Result mis = render(s, 0, "", false, false);
                agree(mis, render(s, -1, "", false, false), .045);
                agree(mis, render(s, -2, "", false, false), .045);
                Result reference = render(s, 0, "value", false, false);
                agree(mis, reference, .045);
                if (s == Set.DOOR) {
                    agree(mis, render(s, 0, "vec3(.2,.4,1)", false, false), .045);
                    Result fog = render(s, 0, "", false, true);
                    agree(fog, render(s, 0, "value", false, true), .055);
                    agree(fog, render(s, 0, "", true, true), .055);
                }
            }
            if (!REPORT) System.out.println("PASS local light selection, reverse MIS, fog, CPU and pack overrides");
        } finally { NativeBridge.offlineClose(); }
    }
}
