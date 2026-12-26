import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.HeightFog;
import dev.spectralgi.api.FogVolume;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Controlled column, closed room and finite lamp in the two live walks. */
public final class LiveFogTest {
    static final int W = 72, H = 48, N = W * H, RGB = 1 | 4 | 32;
    static final int PACKET = RGB | NativeBridge.SPECTRAL_WALK;
    static final ByteBuffer film = buffer(N * 16);
    static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    // The two sides share winding by exchanging their short axis.
    static void face(ByteBuffer b, int axis, float level, float span, boolean high, boolean lamp) {
        float[] p = new float[3];
        p[axis] = level;
        for (int i = 0; i < 4; i++) {
            p[(axis + 2) % 3] = i < 2 ? -span : span;
            p[(axis + 1) % 3] = (i == 0 || i == 3) == high ? span : -span;
            for (float v : p) b.putFloat(v);
            b.putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        b.putInt(lamp ? 5 | (24 << 8) : 0);
    }

    static void room(boolean closed, boolean lamp, float offset) {
        var b = buffer(700);
        face(b, 1, -4, 4, false, false);
        if (closed) {
            face(b, 1, 4, 4, true, false);
            for (int axis : new int[]{0,2}) {
                face(b, axis, -4, 4, false, false);
                face(b, axis, 4, 4, true, false);
            }
        }
        if (lamp) face(b, 1, 2.5f, 1.75f, true, true);
        int n = b.position() / 100;
        // Move the actual vertices, the camera and the fog together. At
        // block 1024 a float step is large compared with a contact gap.
        for (int q = 0; q < n; q++) for (int v = 0; v < 4; v++) for (int k = 0; k < 3; k++) {
            int pos = q * 100 + v * 24 + k * 4;
            b.putFloat(pos, b.getFloat(pos) + offset);
        }
        NativeBridge.section(0, 0, 0, b.flip(), n);
        NativeBridge.offlineSection(0, 0, 0, b.rewind(), n);
    }

    static float[] camera(boolean direct, HeightFog fog) {
        float[] c = new float[32];
        c[4] = direct ? 1 : -1;
        c[6] = 1;
        c[11] = c[4];
        // The entire film lies inside the solar disc for direct views.
        c[12] = direct ? .001f : .45f;
        c[13] = (float)W / H;
        c[15] = 1;
        c[17] = 1;
        c[18] = -1;
        c[23] = 96;
        c[27] = 1;
        var env = Environment.from(c).heightFog(fog);
        return GraphicsProgram.compile("spectralgi 1\nsky=0").apply(env.snapshot());
    }

    // A horizontal camera sees only a black sky. The lamp above the
    // frame can illuminate the film solely through a volume collision.
    static void lampCloud() throws InterruptedException {
        room(false, true, 0);
        float[] air = camera(false, null);
        air[2] = -1.5f;
        air[4] = air[11] = air[17] = 0;
        air[5] = air[10] = 1;
        air[12] = .23f;
        var fog = Environment.from(air).fogVolumes(java.util.List.of(
                new FogVolume(0, 0, .8f, 1.6f, 1.7f, 1.9f, .64f))).snapshot();
        double a = live(air, RGB, 24);
        double b = live(fog, RGB, 192);
        double p = live(fog, PACKET, 192);
        double ref = photo(fog);
        double host = cpu(fog);
        System.out.printf(Locale.ROOT, "side lamp air=%.7f rgb=%.7f packet=%.7f photo=%.7f cpu=%.7f%n", a, b, p, ref, host);
        check(a == 0 && b > .01, "RGB lost the droplet contribution of a lamp outside the frame");
        check(ref > .01 && Math.abs(host / ref - 1) < .05 && Math.abs(p / ref - 1) < .05
                        && Math.abs(b / ref - 1) < .05,
                "local droplet scattering under a finite lamp");
    }

    static double mean(int passes, boolean sum) {
        double total = 0;
        for (int i = 0; i < N; i++) {
            float count = film.getFloat(i * 16 + 12);
            if (count != passes) throw new AssertionError("pixel " + i + " has " + count + " samples, expected " + passes);
            double g = film.getFloat(i * 16 + 4);
            check(Double.isFinite(g), "nonfinite pixel");
            total += g;
        }
        return total / (sum ? N * passes : N);
    }

    static void checkDark(String mode, float offset) {
        double peak = 0;
        for (int i = 0; i < N; i++) for (int k = 0; k < 3; k++)
            peak = Math.max(peak, Math.abs(film.getFloat(i * 16 + k * 4)));
        System.out.printf(Locale.ROOT, "closed mode=%s offset=%.1f peak=%.8g%n", mode, offset, peak);
        check(peak == 0, "light leak in " + mode + " at " + offset + ", peak " + peak);
    }

    static double live(float[] c, int flags, int frames) {
        for (int i = 0; i < frames; i++) NativeBridge.render(0, W, H, c, flags, 6, 0);
        NativeBridge.readLinear(film);
        return mean(frames, false);
    }

    static void begin(float[] c) {
        float[] settings = {0,3,1,1,0,8,1,1,1,1,0,0,1,0,.012f,.5f,0,147,0,.05f,.75f,.3f,0};
        NativeBridge.offlineBegin(W, H, settings, c, null, true);
    }

    static double photo(float[] c) {
        begin(c);
        for (int i = 0; i < 16; i++) NativeBridge.offlineRender(16, 0, 0, W, H);
        NativeBridge.offlineRead(film, null, null, null, null);
        return mean(256, true);
    }

    static double cpu(float[] c) throws InterruptedException {
        begin(c);
        int count = 96;
        NativeBridge.offlineCpuSchedule(0, count);
        NativeBridge.offlineCpuStart(6);
        try {
            long end = System.nanoTime() + 60_000_000_000L;
            while (NativeBridge.offlineCpuPasses() < count && System.nanoTime() < end) Thread.sleep(10);
        } finally {
            NativeBridge.offlineCpuStop();
        }
        // CPU readback adds to the supplied film for hybrid rendering.
        for (int i = 0; i < film.capacity(); i += 8) film.putLong(i, 0);
        NativeBridge.offlineCpuRead(film, null, null, null);
        return mean(count, true);
    }

    public static void main(String[] args) throws InterruptedException {
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.offlineReset();
            var atlas = buffer(4).putInt(0, 0xffbcbcbc);
            NativeBridge.atlas(1, 1, atlas);
            NativeBridge.offlineAtlas(1, 1, atlas);
            room(false, false, 0);
            HeightFog layer = new HeightFog(.24f, 1, 3, 0);
            // The direct beam traverses one constant block, then 9.2 scale
            // heights. An isotropic return into this cone is under 1e-4.
            double expected = Math.exp(-.24 * (1 + 3 * (1 - Math.exp(-9.2))));
            int[] walks = {RGB, PACKET};
            for (int flags : walks) {
                double clear = live(camera(true, null), flags, 12);
                double beam = live(camera(true, layer), flags, 96);
                double ratio = beam / clear;
                System.out.printf(Locale.ROOT, "walk=%d beam=%.7f predicted=%.7f clear=%.4f%n", flags, ratio, expected, clear);
                check(clear > 1 && Math.abs(ratio - expected) < .009, "beam attenuation");
            }
            // Only local droplet clouds. The live reference must forget
            // samples from the previous frame even when only the radii change.
            for (int flags : walks) {
                double clear = live(camera(true, null), flags, 12);
                for (float r : new float[]{1, 2}) {
                    var v = new FogVolume(0, 4, 0, 4, r, 3, .42f);
                    var cam = Environment.from(camera(true, null)).fogVolumes(java.util.List.of(v)).snapshot();
                    double t = Math.exp(-16.*r*.42/15);
                    double ratio = live(cam, flags, 96) / clear;
                    System.out.printf(Locale.ROOT, "local walk=%d T=%.7f predicted=%.7f%n", flags, ratio, t);
                    check(Math.abs(ratio - t) < .01, "local attenuation");
                }
            }
            var puff = new FogVolume(0, 4, 0, 4, 2, 3, .42f);
            var mist = Environment.from(camera(true, null)).fogVolumes(java.util.List.of(puff)).snapshot();
            double exact = Math.exp(-32*.42/15);
            double shot = photo(mist) / photo(camera(true, null));
            double host = cpu(mist) / cpu(camera(true, null));
            System.out.printf(Locale.ROOT, "local photo=%.7f CPU=%.7f predicted=%.7f%n", shot, host, exact);
            check(Math.abs(shot - exact) < .01 && Math.abs(host - exact) < .01, "local photo attenuation");
            for (float offset : new float[]{0, 1024, -1024}) {
                room(true, false, offset);
                var sealed = camera(false, new HeightFog(.1f, offset, 2, .45f));
                sealed[0] = sealed[1] = sealed[2] = offset;
                if (offset < 0) sealed[14] = 1;
                for (int flags : walks) {
                    live(sealed, flags, 128);
                    checkDark("walk " + flags, offset);
                }
                photo(sealed);
                checkDark("photo", offset);
                cpu(sealed);
                checkDark("CPU", offset);
            }
            var c = camera(false, new HeightFog(.1f, 0, 2, .45f));
            room(true, true, 0);
            double reference = photo(c);
            double scalar = cpu(c);
            System.out.printf(Locale.ROOT, "lamp green cpu=%.6f%n", scalar);
            check(Math.abs(scalar / reference - 1) < .05, "CPU lamp in height fog");
            double packet = live(c, PACKET, 192);
            double rgb = live(c, RGB, 192);
            System.out.printf(Locale.ROOT, "lamp green offline=%.6f packet=%.6f rgb=%.6f%n", reference, packet, rgb);
            check(reference > .01 && Math.abs(packet / reference - 1) < .05, "lamp in height fog");
            check(rgb > .01, "RGB lost lamp");
            lampCloud();
            System.out.println("PASS live fog attenuation, lamp and occlusion");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
