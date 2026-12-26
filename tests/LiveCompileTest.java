import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** The game can keep drawing raster frames across a cold cache and a program switch.
 * Polling never installs a shader, changes history or borrows Java memory. */
public final class LiveCompileTest {
    private static final int REF = 37, PACKET = REF | NativeBridge.SPECTRAL_WALK;
    private static final int W = 47, H = 31;
    private static final GraphicsProgram EMPTY = GraphicsProgram.EMPTY;
    private static final GraphicsProgram BAND = GraphicsProgram.compile("spectralgi 1\nspectrum=.75*value\nrain_film=value\nprecipitation=value\nstreak=value\npost=tap(uv)");
    private static final GraphicsProgram DIM = GraphicsProgram.compile("spectralgi 1\nspectrum=.18*value\nrain_film=value\nprecipitation=value\nstreak=value\npost=tap(uv)");
    private static final GraphicsProgram OTHER = GraphicsProgram.compile("spectralgi 1\nspectrum=.75*value\nrain_film=value\nprecipitation=value\nstreak=value\npost=value");
    private static final GraphicsProgram GROUND = GraphicsProgram.compile("spectralgi 1\nalbedo=.8*value");
    private static final ByteBuffer FILM = ByteBuffer.allocateDirect(W * H * 16).order(ByteOrder.nativeOrder());

    private static void await(int flags, GraphicsProgram program) throws Exception {
        await(flags, program, false);
    }

    private static void await(int flags, GraphicsProgram program, boolean transmission) throws Exception {
        long start = System.nanoTime(), worst = 0;
        int count = 0;
        for (;;) {
            long before = System.nanoTime();
            boolean ready = NativeBridge.prepareLive(flags, program, transmission);
            long now = System.nanoTime();
            worst = Math.max(worst, now - before);
            ++count;
            if (ready) {
                System.out.printf(Locale.ROOT, "flags %d mask %x polls %d elapsed %.3f ms longest call %.3f ms%n",
                        flags, program.stageBits(), count, (now - start) * 1e-6, worst * 1e-6);
                if (!NativeBridge.prepareLive(flags, program, transmission)) throw new AssertionError("Poll lost completed program");
                return;
            }
            if (now - start > 240_000_000_000L) throw new AssertionError("Program did not finish");
            Thread.sleep(8);
        }
    }

    private static void scene() {
        // Blank cameras without an atmosphere intentionally clear the film.
        // Look at a diffuse plane with a lamp above the eye.
        ByteBuffer b = ByteBuffer.allocateDirect(200).order(ByteOrder.nativeOrder());
        for (int face = 0; face < 2; ++face) {
            float extent = face == 0 ? 8 : 2;
            for (int i = 0; i < 4; ++i) {
                b.putFloat(i >= 2 ? extent : -extent).putFloat(3 * face);
                b.putFloat((i == 0 || i == 3) == (face == 0) ? -extent : extent);
                b.putFloat(.5f).putFloat(.5f).putInt(-1);
            }
            b.putInt(face == 0 ? 0 : 5 | (24 << 8));
        }
        NativeBridge.reset();
        NativeBridge.section(0, 0, 0, b.flip(), 2);
    }

    private static double draw(int flags, GraphicsProgram program, int expected) {
        return draw(flags, program, expected, 0, 1);
    }

    private static double draw(int flags, GraphicsProgram program, int expected, float ev, float gain) {
        float[] c = new float[32];
        c[1] = 1; c[4] = -1; c[6] = 1; c[11] = -1; c[12] = .45f; c[13] = (float) W / H;
        c[14] = 1; c[15] = .2f; c[17] = 1; c[23] = 96; c[26] = ev; c[27] = gain;
        NativeBridge.render(0, W, H, program.apply(c), flags, 4, 0);
        NativeBridge.readLinear(FILM.clear());
        float reported = NativeBridge.historyLength();
        if (reported != expected) throw new AssertionError("Reported history " + reported + " expected " + expected);
        double sum = 0;
        for (int i = 0; i < W * H; ++i) {
            if (FILM.getFloat(16 * i + 12) != expected) throw new AssertionError("History " + FILM.getFloat(16 * i + 12) + " expected " + expected + " at " + i);
            for (int k = 0; k < 3; ++k) sum += FILM.getFloat(16 * i + 4 * k);
        }
        if (!(sum > 0 && Double.isFinite(sum))) throw new AssertionError("Invalid radiance " + sum);
        return sum;
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            scene();
            await(PACKET, EMPTY, true);
            if (!NativeBridge.prepareLive(PACKET, EMPTY)) throw new AssertionError("Warmup lost the ordinary path");
            draw(PACKET, EMPTY, 1);
            // Ask for a pack, then temporarily go back to the current renderer.
            NativeBridge.prepareLive(REF, BAND);
            if (!NativeBridge.prepareLive(PACKET, EMPTY)) throw new AssertionError("Existing camera blocked by pack");
            draw(PACKET, EMPTY, 2, .5f, 0);
            await(REF, BAND);
            draw(PACKET, EMPTY, 3, .5f, 2);
            draw(PACKET, EMPTY, 4);
            double original = draw(REF, BAND, 1); // auto-selection without the explicit spectral bit
            if (!BAND.readsPostImage() || OTHER.readsPostImage() || BAND.stageBits()!=OTHER.stageBits())
                throw new AssertionError("Missing derived stage dependency");
            // Same mask, different program. Re-linking or capturing the previous
            // value would defeat hot reload. Tap and point post have distinct
            // verified masks despite matching stage names.
            if (!NativeBridge.prepareLive(REF, DIM)) throw new AssertionError("Re-linked identical stage set");
            double dim = draw(REF, DIM, 1);
            if (!(dim < .4 * original)) throw new AssertionError("Stale program " + dim + " / " + original);
            NativeBridge.prepareLive(REF, OTHER);
            draw(REF, DIM, 2);
            await(REF, OTHER);
            if (!(draw(REF, OTHER, 1)>2 * dim)) throw new AssertionError("General program was not installed");
            if (!NativeBridge.prepareLive(REF, BAND)) throw new AssertionError("Lost warm stage set");
            draw(REF, BAND, 1);
            await(REF, EMPTY);
            draw(REF, EMPTY, 1);
            draw(REF, EMPTY, 2, -.25f, 0);
            // A direct call must consume the matching future even without another poll.
            NativeBridge.prepareLive(REF, GROUND);
            draw(REF, GROUND, 1);
            await(REF, GROUND);
            draw(REF, GROUND, 2);
        } finally { NativeBridge.close(); }
        // Shut down immediately after kicking off unrelated links. Both
        // tasks must release their groups before the OptiX device context.
        NativeBridge.load();
        try {
            NativeBridge.prepareLive(REF, BAND);
            NativeBridge.prepareLive(REF, EMPTY);
        } finally { NativeBridge.close(); }
        NativeBridge.load();
        try {
            scene();
            await(PACKET, EMPTY);
            draw(PACKET, EMPTY, 1);
        } finally { NativeBridge.close(); }
        System.out.println("PASS live compilation, interruption and history");
    }
}
