import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.LeafOptics;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.SnowCoating;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Compare intrinsic spectra against the adding equations of an independent diffuse slab. */
public final class SnowQueryTest {
    static final int[] NM = {470, 620, 700, 810};
    static final double[] ICE = {.00522974913, .173902355, .520606783, 2.17196529};
    static final Vec3 ABOVE = new Vec3(.375f, 1, .625f), DOWN = new Vec3(0, -1, 0);
    static final float MASS = 8, RADIUS = 2000;
    static final double S = .75 * (1 - .85) * .5 * MASS * 3.e6 / (917 * RADIUS);

    static ByteBuffer data(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }

    static SceneSnapshot scene(boolean snow, int material) {
        var s = new SceneSnapshot();
        s.camera[1] = 2; s.camera[4] = -1; s.camera[6] = 1; s.camera[11] = -1;
        s.camera[12] = .5f; s.camera[13] = 1; s.camera[15] = s.camera[17] = 1;
        s.camera[18] = -1; s.camera[23] = 96; s.camera[27] = 1;
        if (snow) s.camera = GraphicsProgram.compile("spectralgi 1\nsnow=vec3(source.x,value.y,0)\n")
                .apply(Environment.from(s.camera).snowCoating(new SnowCoating(MASS, RADIUS)).snapshot());
        s.atlasW = s.atlasH = s.atlasUvRows = 1;
        s.atlas = data(4).putInt(0, 0xff797979);
        var q = data(100);
        for (int i = 0; i < 4; i++)
            q.putFloat(i < 2 ? -4 : 4).putFloat(0).putFloat(i == 0 || i == 3 ? -4 : 4)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(material);
        s.sections.add(new SceneSnapshot.Section(0, 0, 0, 1, q.flip()));
        return s;
    }

    record Flux(double r, double t) {}
    static Flux slab(int i, double r, double t, double thickness) {
        double k = (2 * 1.6 / 917) * MASS * ICE[i];
        k *= thickness / S;
        double x = Math.sqrt(k * (k + 2 * thickness));
        double b = x * Math.cosh(x) + (k + thickness) * Math.sinh(x);
        double rr = thickness * Math.sinh(x) / b, tt = x / b;
        return new Flux(rr + tt * tt * r / (1 - r * rr), tt * t / (1 - r * rr));
    }
    static void near(double a, double b, double eps, String what) {
        if (!(Math.abs(a - b) < eps)) throw new AssertionError(what + " got " + a + " expected " + b);
    }
    static RayBatch trace(boolean snow) {
        var rays = new RayBatch(NM.length);
        try (var scene = RayScene.open(scene(snow, 0))) {
            for (int nm : NM) rays.intersect(ABOVE, DOWN, nm, 0, RayBatch.LOOK);
            scene.trace(rays);
        }
        return rays;
    }
    static void opaque() {
        var bare = trace(false);
        var ice = trace(true);
        double max = 0;
        for (int i = 0; i < NM.length; i++) {
            var a = bare.get(i);
            var b = ice.get(i);
            near(a.snowScattering(), 0, 1.e-6, "bare");
            near(b.snowScattering(), S, 2.e-6, "scattering");
            double ref = slab(i, a.reflectance(), 0, S).r;
            max = Math.max(max, Math.abs(ref - b.reflectance()));
            System.out.printf(Locale.ROOT, "%d nm bare %.6f snow %.6f expected %.6f%n",
                    NM[i], a.reflectance(), b.reflectance(), ref);
        }
        near(max, 0, 3.e-5, "coated spectral response");
    }
    static void leaf(LeafOptics profile, int code) {
        var s = scene(false, profile.apply(0x104));
        s.camera = GraphicsProgram.compile("spectralgi 1\nreflectance=.7\nsnow=vec3(source.x,value.y,0)\n")
                .apply(Environment.from(s.camera).snowCoating(new SnowCoating(MASS, RADIUS)).snapshot());
        s.pbrW = s.pbrH = 1;
        s.spec = data(4).putInt(0, MaterialTexture.spec(.82f, 10, code, 255));
        s.normal = data(4).putInt(0, 0xffff8080);
        var below = new Vec3(.375f, -1, .625f);
        var up = new Vec3(0, 1, 0);
        var rays = new RayBatch(3 * NM.length);
        try (var scene = RayScene.open(s)) {
            for (int nm : NM) {
                rays.evaluate(ABOVE, DOWN, nm, 7, 0, 0, RayBatch.LOOK, up);
                rays.evaluate(ABOVE, DOWN, nm, 7, 0, 0, RayBatch.LOOK, DOWN);
                rays.evaluate(below, up, nm, 7, 0, 0, RayBatch.LOOK, up);
            }
            scene.trace(rays);
        }
        double t = (code - 65) / 380.;
        for (int i = 0; i < NM.length; i++) {
            var a = rays.get(3 * i);
            var b = rays.get(3 * i + 1);
            var c = rays.get(3 * i + 2);
            if (!a.leaf() || a.leafOptics() != profile || !(b.pdf() > 0 && b.reversePdf() > 0))
                throw new AssertionError("missing leaf or proposal");
            near(a.snowScattering(), S, .00013, "leaf scattering");
            near(a.translucency(), t / (1 + a.snowScattering()), 1.e-6, "proposal");
            double factor = profile == LeafOptics.NONE ? 1 :
                    profile.transmittance(NM[i]) / profile.reflectance(NM[i]);
            double r = .7 * (1 - t);
            Flux ref = slab(i, r, Math.min(1 - r, .7 * t * factor), a.snowScattering());
            near(a.leafReflection(), ref.r, 3.e-6, "reflected flux");
            near(a.leafTransmission(), ref.t, 3.e-6, "transmitted flux");
            near(c.leafReflection(), ref.r, 3.e-6, "reverse reflected flux");
            near(c.leafTransmission(), ref.t, 3.e-6, "reverse transmitted flux");
            near(a.fresnel(), 0, 1.e-7, "response union");
            near(b.weight(), c.weight(), 2.e-6, "reciprocity");
            near(b.reversePdf(), c.pdf(), 2.e-6, "reverse PDF");
            double f = a.f0().x();
            double coupling = 28. / (23 * Math.PI) * Math.pow(31. / 32, 2) * (1 - f);
            double ggx = f / (4 * Math.PI * a.alpha() * a.alpha());
            near(a.weight(), coupling * ref.r + ggx, 1.e-5, "reflected BSDF");
            near(b.weight(), coupling * ref.t, 1.e-5, "transmitted BSDF");
        }
    }
    public static void main(String[] args) {
        opaque();
        leaf(LeafOptics.NONE, 117);
        leaf(LeafOptics.OAK, 255);
        System.out.println("PASS snow spectra on query hits");
    }
}
