import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Result;
import dev.spectralgi.api.RayScene;
import java.nio.file.Path;
import static dev.spectralgi.api.RayBatch.*;

/**
 * Replay shots-secondary-terrain.txt from a disposable game. Force both branches of each glass
 * hit and compare geometry in metres, independent of denoising, exposure and random walk colour.
 */
public final class SecondaryTerrainTest {
    private static final int WIDTH = 800, HEIGHT = 450, PIXELS = WIDTH * HEIGHT;
    private record Hits(float[] reflection, float[] transmission) {}
    private record Diff(int pairs, int changedReflection, int changedTransmission, int changedMask) {}

    private static float distance(Result hit) {
        if (hit.event() == Event.SKY) return -1;
        if (!Float.isFinite(hit.distance())) throw new AssertionError("invalid distance");
        return hit.distance();
    }

    private static Hits trace(Path file, SceneSnapshot reference) throws Exception {
        SceneSnapshot scene = SceneSnapshot.load(file);
        scene.camera = reference.camera.clone();
        scene.camera[0] += reference.originX - scene.originX;
        scene.camera[2] += reference.originZ - scene.originZ;
        Hits hits = new Hits(new float[PIXELS], new float[PIXELS]);
        RayBatch primary = new RayBatch(MAX_RAYS), secondary = new RayBatch(MAX_RAYS), outside = new RayBatch(MAX_RAYS/2);
        int[] pixel = new int[MAX_RAYS/2];
        try (var rays = RayScene.open(scene)) {
            for (int start = 0; start < PIXELS; start += MAX_RAYS/2) {
                primary.clear();
                secondary.clear();
                outside.clear();
                int n = Math.min(PIXELS - start, MAX_RAYS/2);
                for (int i = 0; i < n; i++) {
                    int p = start + i;
                    Vec3 d = rays.direction((p % WIDTH + .5f)/WIDTH, 1 - (p / WIDTH + .5f)/HEIGHT);
                    rays.primary(primary, d, 550, p, REFLECT);
                    rays.primary(primary, d, 550, p, TRANSMIT);
                }
                rays.trace(primary);
                for (int i = 0; i < n; i++) {
                    Result r = primary.get(2*i), t = primary.get(2*i+1);
                    if (r.kind() != 1 || !r.delta() || !(t.weight() > 0)) continue;
                    pixel[secondary.size()/2] = start + i;
                    secondary.follow(r, 0);
                    secondary.follow(t, TRANSMIT);
                }
                if (secondary.size() == 0) continue;
                rays.trace(secondary);
                for (int i = 0; i < secondary.size(); i += 2) {
                    Result exit = secondary.get(i+1);
                    if (!(exit.weight() > 0)) continue;
                    int p = pixel[i/2];
                    hits.reflection[p] = distance(secondary.get(i));
                    pixel[outside.size()] = p;
                    outside.follow(exit, 0);
                }
                if (outside.size() == 0) continue;
                rays.trace(outside);
                for (int i = 0; i < outside.size(); i++) hits.transmission[pixel[i]] = distance(outside.get(i));
            }
        }
        return hits;
    }

    /** Independent geometry for the unframed three by three pane. At 550 nm a ray must exit the
     * back face to reach the background directly. Its first encounter with a side face is TIR.
     * The reflected branch intersects a separate 1 x 17 x 16 box behind the eye. */
    private static boolean aperture(SceneSnapshot reference, Hits empty, Hits wall) {
        float[] c = reference.camera;
        int pairs = 0, reached = 0, maskErrors = 0, wallErrors = 0;
        final double index = 1.518522; // BK7, 550 nm
        for (int p = 0; p < PIXELS; p++) {
            double u = (2*(p % WIDTH + .5)/WIDTH - 1)*c[12]*c[13];
            double v = (1 - 2*(p / WIDTH + .5)/HEIGHT)*c[12];
            double dx = c[3] + u*c[6] + v*c[9], dy = c[4] + u*c[7] + v*c[10], dz = c[5] + u*c[8] + v*c[11];
            double t = (1063 - reference.originX - c[0])/dx;
            double y = c[1] + t*dy, z = c[2] + reference.originZ + t*dz;
            double transverse = dy*dy + dz*dz;
            double through = 1 / Math.sqrt(index*index*(dx*dx + transverse) - transverse);
            double backY = y + dy*through, backZ = z + dz*through;
            boolean valid = t > 0 && y >= 82 && y < 85 && z >= 817 && z < 820
                    && backY >= 82 && backY < 85 && backZ >= 817 && backZ < 820;
            if (valid) pairs++;
            if (valid != (empty.reflection[p] != 0)) maskErrors++;
            if (!valid) continue;
            double a = (86-y)/dy, b = (103-y)/dy, f = (816-z)/dz, g = (832-z)/dz;
            double near = Math.max(37/dx, Math.max(Math.min(a,b), Math.min(f,g)));
            double far = Math.min(38/dx, Math.min(Math.max(a,b), Math.max(f,g)));
            if (near >= far) continue;
            reached++;
            double length = near*Math.sqrt(dx*dx + transverse);
            if (Math.abs(wall.reflection[p] - length) > .005) wallErrors++;
        }
        System.out.printf("analytic through %d, mask errors %d, expected wall hits %d, distance errors %d%n",
                pairs, maskErrors, reached, wallErrors);
        // Only rays on a texel/triangle seam or the numerical offset at the rim can disagree.
        return pairs > PIXELS/5 && reached > 10000 && maskErrors*1000 < pairs && wallErrors*500 < reached;
    }

    private static Diff compare(Hits before, Hits after) {
        int pairs = 0, changedR = 0, changedT = 0, mask = 0;
        for (int i = 0; i < PIXELS; i++) {
            if (before.reflection[i] == 0 || after.reflection[i] == 0) {
                if (before.reflection[i] != after.reflection[i]) mask++;
                continue;
            }
            pairs++;
            if (Math.abs(before.reflection[i] - after.reflection[i]) > .005f) changedR++;
            if (Math.abs(before.transmission[i] - after.transmission[i]) > .005f) changedT++;
        }
        return new Diff(pairs, changedR, changedT, mask);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]), plate = dir.resolve("plate.sgscene");
        SceneSnapshot reference = SceneSnapshot.load(plate);
        Hits original = trace(plate, reference);
        boolean ok = true;
        for (String step : new String[]{"wall", "gone", "return"}) {
            Hits after = trace(dir.resolve(step + ".sgscene"), reference);
            if (step.equals("wall")) ok &= aperture(reference, original, after);
            Diff diff = compare(original, after);
            System.out.println(step + " " + diff);
            ok &= diff.changedMask == 0 && diff.changedTransmission == 0;
            ok &= step.equals("wall") ? diff.changedReflection > 1000 : diff.changedReflection == 0;
        }
        if (!ok) throw new AssertionError("secondary terrain mismatch");
        System.out.println("PASS");
    }
}
