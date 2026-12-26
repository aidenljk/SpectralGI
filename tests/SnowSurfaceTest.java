import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.PrecipitationField;
import dev.spectralgi.api.SnowCoating;

import java.util.Arrays;
import java.util.Locale;

/** A neutral court lit by a uniform dome. Compare powder, coarse grains,
 * warm cells, a roof, and pack-controlled coverage at equal illumination. */
public final class SnowSurfaceTest {
    static double court(int radius, boolean roof, boolean cpu, byte phase, String hook) throws Exception {
        return WetSurfaceTest.receiver(54, roof, cpu, base -> {
            var e = Environment.from(base).wetSurfaces(false);
            if (radius > 0) e.snowCoating(new SnowCoating(1.1f, radius));
            if (phase >= 0) {
                byte[] map = new byte[PrecipitationField.SIZE];
                Arrays.fill(map, phase);
                e.precipitationField(new PrecipitationField(-28, -28, -28, 4, map));
            }
            return hook == null ? e.snapshot() :
                    GraphicsProgram.compile("spectralgi 1\nsnow=" + hook).apply(e.snapshot());
        });
    }

    static double raw(int radius, boolean roof) throws Exception {
        return court(radius, roof, false, (byte)-1, null);
    }

    static boolean same(double actual, double expected) {
        return Math.abs(actual / expected - 1) < .001;
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            var cold = PrecipitationField.SNOW;
            double bare = raw(0, false), fresh = raw(80, false), aged = raw(440, false);
            double cpu = court(80, false, true, cold, null);
            double rain = court(80, false, false, PrecipitationField.RAIN, null);
            double desert = court(80, false, false, PrecipitationField.DRY, null);
            double roof = raw(0, true), sheltered = raw(80, true);
            double cut = court(80, false, false, cold, "vec3(0,value.y,value.z)");
            double keep = court(80, false, false, cold, "vec3(value.x*step(79,source.y)*source.z,value.y,value.z)");
            System.out.printf(Locale.ROOT,
                    "bare %.6f fresh %.6f aged %.6f CPU %.6f rain %.6f dry %.6f roof %.6f/%.6f hook %.6f/%.6f%n",
                    bare, fresh, aged, cpu, rain, desert, roof, sheltered, cut, keep);
            if (!(bare > 0 && fresh > aged * 1.18 && aged > bare * 1.2 && Math.abs(cpu / fresh - 1) < .025 &&
                    same(rain, bare) && same(desert, bare) && roof > 0 && same(sheltered, roof) &&
                    same(cut, bare) && same(keep, fresh)))
                throw new AssertionError("Snow transport");
            System.out.println("PASS optical grain size, shelter, climate, snow hook, CPU / GPU");
        } finally { NativeBridge.offlineClose(); }
    }
}
