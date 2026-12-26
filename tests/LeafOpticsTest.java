import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.LeafOptics;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.Pigment;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A double-sided leaf measured at the same point from both sides, on and between knots. */
public final class LeafOpticsTest {
    static final Vec3 ABOVE = new Vec3(.375f, 1, .625f), BELOW = new Vec3(.375f, -1, .625f);
    static final Vec3 UP = new Vec3(0, 1, 0), DOWN = new Vec3(0, -1, 0);
    static final int FOLIAGE = 0x104, COUNT = 2 * (830 - 360) + 1;

    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
    static void near(double x, double y, double tolerance, String what) {
        if (!(Math.abs(x - y) <= tolerance)) throw new AssertionError(what + " got " + x + " expected " + y);
    }
    static void rejects(Runnable run) {
        try { run.run(); throw new AssertionError("Invalid access"); }
        catch (IllegalArgumentException | IllegalStateException expected) {}
    }
    static void catalogue() {
        for (var p : LeafOptics.values()) {
            for (var pigment : Pigment.values()) {
                int base = pigment.apply(FOLIAGE), tagged = p.apply(base);
                check(LeafOptics.attached(tagged) == p && Pigment.attached(tagged) == pigment, "tags");
                check(LeafOptics.NONE.apply(tagged) == base && pigment.apply(p.apply(FOLIAGE)) == tagged,
                        "tag independence");
            }
            for (int other : new int[] {0, 4, 0x10400, 0x109, 0x8104, 0x7b0104, 0xa60104, 0xa55404})
                check(LeafOptics.attached(other) == LeafOptics.NONE && p.apply(other) == other, "reserved");
            if (p == LeafOptics.NONE) continue;
            for (int i = 400; i <= 830; i++) {
                double r = p.reflectance(i), t = p.transmittance(i);
                check(r > 0 && t >= 0 && r + t <= 1.000001, "passivity");
                if (i == 830) break;
                near(p.reflectance(i + .25), r * .75 + p.reflectance(i + 1) * .25, 1.e-14, "R interpolation");
                near(p.transmittance(i + .25), t * .75 + p.transmittance(i + 1) * .25, 1.e-14, "T interpolation");
            }
        }
        rejects(() -> LeafOptics.NONE.transmittance(550));
        rejects(() -> LeafOptics.PINE.transmittance(Double.NaN));
        rejects(() -> LeafOptics.BIRCH.reflectance(399.99));
        rejects(() -> LeafOptics.ASPEN.transmittance(830.01));
        var oak = LeafOptics.OAK;
        near(oak.transmittance(440) / oak.reflectance(440), .1018, .001, "oak blue");
        near(oak.transmittance(550) / oak.reflectance(550), .8636, .001, "oak green");
    }

    static ByteBuffer data(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static RayScene open(LeafOptics p, float d, boolean wet, String extra) {
        var s = new SceneSnapshot();
        s.camera[1] = 2; s.camera[4] = -1; s.camera[6] = 1; s.camera[11] = -1;
        s.camera[12] = .5f; s.camera[13] = 1; s.camera[15] = s.camera[17] = 1;
        s.camera[18] = -1; s.camera[23] = 96; s.camera[27] = 1;
        if (wet) s.camera = Environment.from(s.camera).wetSurfaces(true).weather(0,0,0,1).snapshot();
        s.camera = GraphicsProgram.compile("spectralgi 1\nreflectance=" + d + "\n" + extra).apply(s.camera);
        s.atlasW = s.atlasH = s.atlasUvRows = s.pbrW = s.pbrH = 1;
        s.atlas = data(4).putInt(0, 0xffaf6b34);
        s.spec = data(4).putInt(0, MaterialTexture.spec(.82f, 10, 255, 255));
        s.normal = data(4).putInt(0, 0xffff8080);
        var q = data(100);
        for (int i = 0; i < 4; i++) q.putFloat(i < 2 ? -4 : 4).putFloat(0).putFloat(i == 0 || i == 3 ? -4 : 4)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(p.apply(Pigment.OAK.apply(FOLIAGE)));
        s.sections.add(new SceneSnapshot.Section(0, 0, 0, 1, q.flip()));
        return RayScene.open(s);
    }

    static RayBatch trace(LeafOptics p, float d) { return trace(p, d, false, ""); }

    static RayBatch trace(LeafOptics p, float d, boolean wet, String extra) {
        var rays = new RayBatch(COUNT * 3);
        try (var scene = open(p, d, wet, extra)) {
            for (int i = 0; i < COUNT; i++) {
                float nm = 360 + .5f * i;
                rays.evaluate(ABOVE, DOWN, nm, 7, 0, 0, RayBatch.LOOK, UP);
                rays.evaluate(ABOVE, DOWN, nm, 7, 0, 0, RayBatch.LOOK, DOWN);
                rays.evaluate(BELOW, UP, nm, 7, 0, 0, RayBatch.LOOK, UP);
            }
            scene.trace(rays);
        }
        return rays;
    }
    static void gpu(float d) {
        var reference = trace(LeafOptics.NONE, d);
        double max = 0;
        for (var p : LeafOptics.values()) {
            if (p == LeafOptics.NONE) continue;
            var rays = trace(p, d);
            for (int i = 0; i < rays.size(); i += 3) {
                var reflected = rays.get(i);
                var front = rays.get(i + 1);
                var back = rays.get(i + 2);
                var control = reference.get(i + 1);
                for (var x : new RayBatch.Result[] {reflected, front, back}) {
                    check(x.event() == RayBatch.Event.SURFACE && x.leafOptics() == p && x.pigment() == Pigment.OAK,
                            "wrong material");
                    near(x.translucency(), .5, 1.e-5, "lobe weight");
                    near(x.reflectance(), d, 1.e-5, "diffuse stage");
                }
                near(reflected.weight(), reference.get(i).weight(), 1.e-6, "reflected side");
                check(control.weight() > 0 && front.pdf() > 0, "missing support");
                near(front.pdf(), control.pdf(), 1.e-6, "proposal");
                near(front.reversePdf(), back.pdf(), 1.e-6, "reverse density");
                near(front.weight(), back.weight(), 1.e-6, "reciprocity");
                double nm = Math.max(400, front.nm());
                double ratio = Math.min(p.transmittance(nm) / p.reflectance(nm), (2 - d) / d);
                near(reflected.leafReflection(), .5 * d, 1.e-6, "reflection query");
                near(front.leafTransmission(), .5 * d * ratio, 2.e-6, "transmission query");
                near(back.leafTransmission(), front.leafTransmission(), 1.e-6, "reverse transmission query");
                max = Math.max(max, Math.abs(front.weight() / control.weight() - ratio));
            }
        }
        System.out.printf(Locale.ROOT, "D=%.2f %d queries, maximum ratio error %.7g%n", d,
                LeafOptics.values().length * COUNT * 3, max);
        near(max, 0, 1.e-5, "measured transmission");
    }
    static void rain() {
        var dry = trace(LeafOptics.OAK, .5f);
        var wet = trace(LeafOptics.OAK, .5f, true, "");
        var bare = trace(LeafOptics.OAK, .5f, true, "rain_film=vec3(1,0,1)\n");
        double max = 0, shift = 0;
        int dark = 0;
        for (int i = 0; i < COUNT * 3; i += 3) {
            var base = dry.get(i+1);
            var forward = wet.get(i+1);
            var back = wet.get(i+2);
            var off = bare.get(i+1);
            check(base.coat() == 0 && forward.coat() > 0 && forward.coat() == back.coat() && off.coat() == 0,
                    "coating coverage on the same upper spray");
            near(forward.weight(), back.weight(), 2.e-6, "wet transmission reciprocity");
            near(forward.reversePdf(), back.pdf(), 2.e-6, "wet reverse PDF");
            near(base.weight(), off.weight(), 2.e-6, "disable film without soaking or pooling");
            near(forward.leafTransmission(), base.leafTransmission(), 1.e-6, "preserve measured substrate");
            double nm = forward.nm();
            double eta = 1.32432 + .0030457e6 / (nm * nm);
            double c = Math.abs(forward.shadingNormal().y());
            double t = Math.sqrt(1 - (1 - c*c) / (eta*eta));
            double rs = (c - eta*t) / (c + eta*t);
            double rp = (eta*c - t) / (eta*c + t);
            double through = 1 - .5 * (rs*rs + rp*rp);
            double expected = 1 - forward.coat()/255.0 * (1 - through*through);
            // The measured oak curve contains zeros in the violet. At
            // those knots enforce zero throughput directly, avoiding 0/0.
            if (LeafOptics.OAK.transmittance(Math.max(400, nm)) == 0) {
                check(base.weight() == 0 && forward.weight() == 0 && back.weight() == 0,
                        "wet film transmitted an opaque wavelength");
                dark++;
                continue;
            }
            check(base.weight() > 0, "no dry transmission in a supported band");
            double ratio = forward.weight() / base.weight();
            max = Math.max(max, Math.abs(ratio - expected));
            shift = Math.max(shift, 1 - ratio);
        }
        check(dark > 0 && dark < COUNT, "missing transparent or opaque bands");
        near(max, 0, 1.e-5, "wet leaf spectral throughput");
        check(shift > .002, "no wet leaf attenuation");
        System.out.printf(Locale.ROOT, "Wet leaf max error %.8g, max attenuation %.8g%n", max, shift);
    }

    public static void main(String[] args) {
        catalogue();
        if (!Boolean.getBoolean("cpuOnly")) {
            gpu(.5f);
            gpu(1);
            rain();
        }
        System.out.println("PASS paired leaf references, shader coupling, reciprocity and legacy tags");
    }
}
