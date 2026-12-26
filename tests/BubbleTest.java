import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.util.List;
import java.util.Locale;
import static dev.spectralgi.api.RayBatch.*;
import static java.lang.Math.*;

/** A falling ray through an analytic column. Independent, co-located
 * water and air volumes check medium selection in the query API. */
public final class BubbleTest {
    private static final Vec3 EYE = WaterPhaseTest.EYE, DOWN = WaterPhaseTest.DOWN;
    private static final int N = MAX_RAYS;
    private static final List<FogVolume> CLOUDS = List.of(
            new FogVolume(0, -1, 0, 1, 1, 1, .9f),
            new FogVolume(0, -1.4f, 0, 1, .5f, 1, .6f));

    private static void near(double value, double goal, double tolerance, String label) {
        WaterPhaseTest.near(value, goal, tolerance, label);
    }

    private static SceneSnapshot tank(boolean bubbles) {
        var s = WaterPhaseTest.column(true, "water = value * 0");
        var frame = Environment.from(s.camera).fogVolumes(List.of(new FogVolume(0, -1, 0, 1, 1, 1, 3)));
        if (bubbles) frame.bubbles(new BubbleField(0, 0, CLOUDS));
        s.camera = frame.snapshot();
        return s;
    }

    private static double opticalDepth(double distance) {
        double tau = 0;
        for (var k : CLOUDS) {
            double r = k.radiusY(), t = clamp((distance + k.y()) / r, -1., 1.);
            tau += r * k.extinction() * (8./15. + t * (1. - t*t * (2./3. - t*t/5.)));
        }
        return tau;
    }

    private static void shadows(boolean enabled, boolean volumes, double referenceGlass) {
        var opts = new RayScene.Options(true, true, volumes, 0, 64, 8, 0, .01f);
        try (var scene = RayScene.open(tank(enabled), opts)) {
            var b = new RayBatch(66);
            for (int i = 1; i <= 64; ++i)
                b.visibility(EYE, DOWN, 550, i / 32f, 1, 3, 0, 0);
            b.visibility(EYE, DOWN, 550, 2, 1, AIR, 0, 0);
            b.visibility(EYE, DOWN, 550, 2, 1, 1, 0, 0);
            scene.trace(b);
            for (int i = 1; i <= 64; ++i) {
                double t = enabled && volumes ? exp(-opticalDepth(i / 32.)) : 1;
                near(b.get(i - 1).segment(), t, 2e-6, "water T");
            }
            near(b.get(64).segment(), volumes ? exp(-3.2) : 1, 2e-6, "air T");
            near(b.get(65).segment(), referenceGlass, 2e-6, "glass T");
        }
    }

    private static void angular(RayScene scene, RayBatch b, RayBatch replay, int nm, double g) {
        b.clear();
        replay.clear();
        for (int i = 0; i < N; ++i) b.step(EYE, DOWN, nm, (i+1)*0x9e3779b9, 3, 0, DIRECT);
        scene.trace(b);
        int n = 0;
        int[] cdf = new int[16];
        double mass = 0, moment = 0, error = 0;
        for (int i = 0; i < N; ++i) {
            var r = b.get(i);
            if (!r.bubble()) {
                if (r.event() != Event.SURFACE) throw new AssertionError("expected bubble or black floor");
                continue;
            }
            if (r.event() != Event.VOLUME || r.metal() != 0 || r.naturalWater() || r.medium() != 3 ||
                    !(r.distance() >= 0 && r.distance() <= 2 && r.weight() > 0 && r.weight() < 1.25f))
                throw new AssertionError("invalid bubble metadata or sample");
            for (int j = 0; j < cdf.length; j++) if (r.distance() < (j+1)/8.) cdf[j]++;
            near(r.segment(), 1, 2e-6, "cancelled scattering survival");
            near(r.phaseG(), g, 2e-6, "Mie mean");
            near(r.pdf()/r.reversePdf(), 1, 3e-6, "proposal reciprocity");
            near(r.weight()*r.pdf()/r.scatter(), 1, 3e-6, "spectral weight");
            mass += r.weight();
            moment += r.weight()*DOWN.dot(r.direction());
            replay.evaluate(EYE, DOWN, nm, (i+1)*0x9e3779b9, 3, 0, 0, r.direction());
            n++;
        }
        scene.trace(replay);
        for (int i = 0, j = 0; i < N; ++i) {
            var a = b.get(i);
            if (!a.bubble()) continue;
            var r = replay.get(j++);
            if (!r.bubble()) throw new AssertionError("replay changed event");
            near(r.pdf()/a.pdf(), 1, 1e-5, "replay PDF");
            near(r.weight()/a.scatter(), 1, 1e-5, "replay phase");
        }
        for (int i = 0; i < cdf.length; i++)
            error = max(error, abs(cdf[i]/(double)N + exp(-opticalDepth((i+1)/8.)) - 1));
        System.out.printf(Locale.ROOT, "%d nm %d bubbles CDF %.6g mass %.6g cosine %.6g%n",
                nm, n, error, mass/n, moment/n);
        near(error, 0, .009, "free flight");
        near(mass/n, 1, .008, "phase integral");
        near(moment/n, g, .008, "mean cosine");
    }

    public static void main(String[] args) {
        double glass;
        try (var scene = RayScene.open(WaterPhaseTest.column(true, ""))) {
            var b = new RayBatch(1);
            b.visibility(EYE, DOWN, 550, 2, 1, 1, 0, 0);
            scene.trace(b);
            glass = b.get(0).segment();
        }
        shadows(false, true, glass);
        shadows(true, true, glass);
        shadows(true, false, glass);
        var b = new RayBatch(N);
        var replay = new RayBatch(N);
        try (var scene = RayScene.open(tank(true))) {
            angular(scene, b, replay, 430, .84235203);
            angular(scene, b, replay, 550, .84573012);
            angular(scene, b, replay, 710, .84825194);
        }
        System.out.println("PASS underwater bubble selection, spectral phase, extinction and replay");
    }
}
