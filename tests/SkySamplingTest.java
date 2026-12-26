import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

import static dev.spectralgi.api.RayBatch.*;

/** Sample direct environment lighting, then query the same directions
 * as escaping rays. Their competing densities must agree, even when
 * the vertical component of the direction has rounded to one. */
public final class SkySamplingTest {
    static final int BATCH = 16384, PASSES = Integer.getInteger("passes", 32);
    static final boolean REPORT = Boolean.getBoolean("reportOnly");
    static final Vec3 ABOVE = new Vec3(0, 1, 0), BELOW = new Vec3(0, -1, 0);

    static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }
    static SceneSnapshot capture(int mode) {
        var s = new SceneSnapshot();
        s.camera[1] = 1; s.camera[4] = -1; s.camera[6] = 1; s.camera[11] = -1;
        s.camera[12] = .5f; s.camera[13] = 1;
        s.camera[15] = -1; s.camera[17] = 1; s.camera[18] = -1;
        s.camera[23] = 64; s.camera[29] = 1;
        s.hdriW = 512; s.hdriH = 256;
        s.hdri = new float[s.hdriW * s.hdriH * 3];
        for (int y = 0; y < s.hdriH; y++) for (int x = 0; x < s.hdriW; x++) {
            float a = switch (mode) {
                case 1 -> y < 4 ? 4096 : 1;
                case 2 -> y >= 252 ? 4096 : 1;
                case 3 -> ((x / 4 + y / 4) & 1) == 1 ? 1.e6f : 1;
                default -> 1;
            };
            int i = (y * s.hdriW + x) * 3;
            Arrays.fill(s.hdri, i, i + 3, a);
        }
        s.atlasW = s.atlasH = 1;
        s.atlas = buffer(4).putInt(0, -1);
        var q = buffer(100);
        for (int i = 0; i < 4; i++) q.putFloat(i < 2 ? -8 : 8).putFloat(0)
                .putFloat(i == 0 || i == 3 ? -8 : 8).putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(0);
        s.sections.add(new SceneSnapshot.Section(0, 0, 0, 1, q.flip()));
        return s;
    }

    static void measure(int mode, RayBatch hits, RayBatch sky) {
        int count = 0, missed = 0, bad = 0, rounded = 0, north = 0, south = 0;
        double max = 0, weight = 0, sq = 0;
        try (var scene = RayScene.open(capture(mode))) {
            for (int pass = 0; pass < PASSES; pass++) {
                hits.clear(); sky.clear();
                for (int i = 0; i < BATCH; i++)
                    hits.step(ABOVE, BELOW, 545, i + BATCH * pass, AIR, AIR, DIRECT);
                scene.trace(hits);
                for (int i = 0; i < BATCH; i++) {
                    var r = hits.get(i);
                    if (r.light() != Light.SKY) {
                        missed++;
                        continue;
                    }
                    Vec3 d = r.lightDirection();
                    sky.intersect(d.y() >= 0 ? ABOVE : BELOW, d, 545, 0, 0);
                    if (Math.abs(d.y()) == 1) rounded++;
                    if (d.y() > .9988f) north++;
                    if (d.y() < -.9988f) south++;
                }
                scene.trace(sky);
                int at = 0;
                for (int i = 0; i < BATCH; i++) {
                    var r = hits.get(i);
                    if (r.light() != Light.SKY) continue;
                    var end = sky.get(at++);
                    if (end.event() != Event.SKY) throw new AssertionError("Unexpected geometry");
                    double a = r.lightPdf(), b = end.lightHitPdf();
                    if (!(a > 0 && b >= 0 && Double.isFinite(a + b))) throw new AssertionError("Invalid density");
                    count++;
                    double e = Math.abs(a - b) / Math.max(a, b);
                    if (e > .001) bad++;
                    max = Math.max(max, e);
                    double v = 1 / (4 * Math.PI * a);
                    weight += v;
                    sq += v * v;
                }
            }
        }
        double avg = weight / count, variance = sq / count - avg * avg;
        System.out.printf(Locale.ROOT, "sky %d count %d dropped %d poles %d/%d rounded %d mismatch %d " +
                "max %.8g mass %.7f var %.7g%n", mode, count, missed, north, south, rounded, bad, max, avg, variance);
        if (!REPORT) {
            if (missed != 0 || bad != 0) throw new AssertionError("Sample and hit PDFs disagree");
            if (mode == 0 && (Math.abs(avg - 1) > .001 || variance > 1.e-5))
                throw new AssertionError("Uniform sky weights");
            if ((mode == 1 && north < count / 2) || (mode == 2 && south < count / 2))
                throw new AssertionError("Lost polar peak");
        }
    }

    public static void main(String[] args) {
        var hits = new RayBatch(BATCH);
        var sky = new RayBatch(BATCH);
        for (int i = 0; i < 4; i++) measure(i, hits, sky);
        if (!REPORT) System.out.println("PASS sky sampling and reverse solid-angle densities");
    }
}
