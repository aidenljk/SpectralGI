import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.HeightFog;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Test Beer-Lambert visibility and the distribution of first collisions through a clipped column. */
public final class HeightFogTest {
    static final int N = 32768;
    static final RayBatch rays = new RayBatch(2 * N);
    static final Vec3 UP = new Vec3(0, 1, 0), DOWN = new Vec3(0, -1, 0), EAST = new Vec3(1, 0, 0);

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    static ByteBuffer data(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }
    static SceneSnapshot scene() {
        var s = new SceneSnapshot();
        s.camera[1] = 2; s.camera[4] = -1; s.camera[6] = 1; s.camera[11] = -1;
        s.camera[12] = .5f; s.camera[13] = 1; s.camera[15] = s.camera[17] = 1;
        s.camera[18] = -1; s.camera[23] = 96; s.camera[27] = 1;
        s.atlasW = s.atlasH = 1;
        s.atlas = data(4).putInt(0, -1);
        var q = data(100);
        for (int i = 0; i < 4; i++) q.putFloat(i < 2 ? -8 : 8).putFloat(-40).putFloat(i == 0 || i == 3 ? -8 : 8)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0, 0, 0, 1, q.putInt(0).flip()));
        return s;
    }

    // Independent midpoint integration over the segment. The height decreases
    // exponentially above y=2. The integration includes the 512 m sphere.
    static double transmittance(Vec3 p, Vec3 d, double length, double rho, double scale) {
        double integral = 0;
        int steps = 1 << 20;
        for (int i = 0; i < steps; i++) {
            double s = length * ((i + .5) / steps);
            double x = p.x() + d.x() * s, y = p.y() - 2 + d.y() * s, z = p.z() + d.z() * s;
            if (x * x + y * y + z * z < 512 * 512 && y < 9.2 * scale)
                integral += Math.exp(-Math.max(0, y) / scale);
        }
        return Math.exp(-integral * rho * length / steps);
    }

    static void column(RayScene scene, Vec3 origin, Vec3 dir, float length, float density, float scale) {
        rays.clear();
        for (int i = 0; i < N; i++) {
            int seed = (i + 73) * 0x9e3779b9;
            rays.visibility(origin, dir, 545, length, seed, 0, 0, 0);
            rays.step(origin, dir, 545, seed, 0, 0, 0);
        }
        scene.trace(rays);
        double expected = transmittance(origin, dir, length, density, scale);
        double sum = 0, sq = 0;
        int[] counts = new int[4];
        for (int i = 0; i < N; i++) {
            var v = rays.get(2 * i);
            var s = rays.get(2 * i + 1);
            check(v.event() == RayBatch.Event.SHADOW && v.segment() >= 0 && v.segment() <= 1, "visibility");
            double t = v.segment();
            sum += t; sq += (t - expected) * (t - expected);
            if (s.event() != RayBatch.Event.VOLUME) continue;
            check(s.distance() >= 0 && Float.isFinite(s.distance()), "invalid collision");
            for (int j = 0; j < 4; j++) if (s.distance() < (j + 1) * .25 * length) counts[j]++;
        }
        double error = 0;
        for (int j = 0; j < 4; j++) {
            double predicted = j == 3 ? expected :
                    transmittance(origin, dir, length * .25 * (j + 1), density, scale);
            error = Math.max(error, Math.abs(1 - predicted - (double) counts[j] / N));
        }
        double rms = Math.sqrt(sq / N);
        System.out.printf(Locale.ROOT, "y=%.3f dy=%.5g L=%.2f T=%.7f exact=%.7f RMS=%.4g CDF=%.5f%n",
                origin.y(), dir.y(), length, sum / N, expected, rms, error);
        check(rms < 6.e-6, "stochastic or biased fog visibility");
        check(error < .014, "wrong free-flight law");
    }

    // The volume extends up to the wall. Check even the last
    // representable point in air, without depending on a lucky path.
    // Validate the spatial hierarchy independently by integrating the density
    // pointwise. This includes an overlap, an off-axis chord, a near miss and
    // an inactive entry. The scene has no water or weather flags.
    static void banks(boolean layer, boolean volumes) {
        var banks = java.util.List.of(new FogVolume(-1, 2, 0, 3, 2, 1, .21f),
                new FogVolume(1, 1.6f, -.35f, 2.5f, 1.1f, 1.4f, .28f),
                new FogVolume(-6, 3.01f, 0, 3, 1, 4, 1.3f),
                new FogVolume(4, 2, 0, 7, 4, 3, 0));
        var s = scene();
        var e = Environment.from(s.camera).fogVolumes(banks);
        if (layer) e.heightFog(new HeightFog(.02f, 3, 1, .4f));
        s.camera = e.snapshot();
        var options = new RayScene.Options(true, true, volumes, 0, 2, 4, .7f, .012f);
        Vec3 start = new Vec3(-8, 2, 0);
        int cuts = 8;
        double[] expected = new double[cuts];
        int[] detected = new int[cuts];
        double tau = 0;
        for (int k = 0; k < cuts; k++) {
            int count = 8192;
            for (int i = 0; i < count; i++) {
                double x = -8 + 2 * k + (2. * i + 1) / count;
                double sigma = layer ? .02 : 0;
                for (var v : banks) {
                    double a = (x - v.x()) / v.radiusX(), b = (2 - v.y()) / v.radiusY(), c = v.z() / v.radiusZ();
                    double q = Math.max(0., 1 - a*a - b*b - c*c);
                    sigma += v.extinction() * q*q;
                }
                tau += sigma * (2. / count);
            }
            expected[k] = volumes ? Math.exp(-tau) : 1;
        }
        try (var scene = RayScene.open(s, options)) {
            rays.clear();
            for (int k = 0; k < cuts; k++) rays.visibility(start, EAST, 570, 2*(k+1), 19, 0, 0, 0);
            for (int i = 0; i < N; i++) rays.step(start, EAST, 470, i*0x9e3779b9, 0, 0, 0);
            scene.trace(rays);
            for (int i = 0; i < N; i++) {
                var r = rays.get(i + cuts);
                if (r.event() != RayBatch.Event.VOLUME) continue;
                for (int k = 0; k < cuts; k++) if (r.distance() < 2*(k+1)) detected[k]++;
            }
            double err = 0;
            for (int k = 0; k < cuts; k++) {
                var r = rays.get(k);
                check(r.event() == RayBatch.Event.SHADOW && Math.abs(r.segment() - expected[k]) < 4.e-6,
                        "local fog at " + k + " got " + r.segment() + ", expected " + expected[k]);
                err = Math.max(err, Math.abs(1 - expected[k] - (double)detected[k]/N));
            }
            System.out.printf(Locale.ROOT, "banks=%b layer=%b T=%.6f max CDF error %.6f%n",
                    volumes, layer, expected[cuts - 1], err);
            check(err < .012, "local fog free flight");
        }
    }

    static void contact(RayScene scene) {
        float wall = -40.f;
        float[] points = {Math.nextUp(wall), wall + .00004f, wall + .00012f, wall + .0002f};
        rays.clear();
        for (float y : points) {
            Vec3 point = new Vec3(1, y, 0);
            rays.intersect(point, DOWN, 545, 1, 0);
            rays.visibility(point, DOWN, 545, 1, 37, 0, 0, 0);
            rays.visibility(point, UP, 545, 1, 37, 0, 0, 0);
        }
        scene.trace(rays);
        for (int i = 0; i < points.length; i++) {
            var hit = rays.get(3 * i);
            check(hit.event() == RayBatch.Event.SURFACE &&
                    Math.abs(hit.distance() - (points[i] - wall)) < 1.e-7, "missed near wall");
            check(rays.get(3 * i + 1).segment() == 0, "leaked shadow ray");
            check(rays.get(3 * i + 2).segment() > 0, "blocked outgoing shadow ray");
        }
    }

    static void probe(float scale, float density) {
        var settings = new RayScene.Options(true, true, true, density, 2, scale, .45f, .012f);
        try (var scene = RayScene.open(scene(), settings)) {
            column(scene, new Vec3(0, 1, 0), UP, 18, density, scale);
            column(scene, new Vec3(0, 19, 0), DOWN, 18, density, scale);
            column(scene, new Vec3(0, 2 + scale, 0), EAST, 4, density, scale);
            column(scene, new Vec3(0, 2 + .5f * scale, 0), new Vec3(1, -.000001f, 0), 5, density, scale);
            column(scene, new Vec3(-515, 2, 0), EAST, 5, density, scale);
            column(scene, new Vec3(0, 19, 0), UP, 8, density, scale);
        }
    }
    public static void main(String[] args) {
        banks(false, true);
        banks(true, true);
        banks(true, false);
        probe(1.5f, .37f);
        probe(.0125f, 2.75f);
        SceneSnapshot foggy = scene();
        foggy.camera = Environment.from(foggy.camera).heightFog(new HeightFog(.24f, 2, 4, .75f)).snapshot();
        Vec3 o = new Vec3(0, 2, 0);
        try (var rays = RayScene.open(foggy)) {
            contact(rays);
            column(rays, o, UP, 19, .24f, 4);
        }
        try (var rays = RayScene.open(foggy, new RayScene.Options(true,true,true,.1f,2,3,.7f,.012f))) {
            column(rays, o, UP, 19, .1f, 3);
        }
        try (var rays = RayScene.open(foggy, new RayScene.Options(true,true,false,0,2,4,.7f,.012f))) {
            column(rays, o, UP, 19, 0, 4);
        }
        System.out.println("PASS analytic fog collision distances and deterministic shadow transmission");
    }
}
