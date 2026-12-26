import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Geometry-only uploads need no new light grid unless an emitter's instance id changes. */
public final class LightGridUpdateTest {
    private static final int FLAGS = 5 | NativeBridge.SPECTRAL_WALK | NativeBridge.SPECTRAL_BALANCED;
    private static final int LAMP = 5 | (1 << 18) | (128 << 19);
    private static long revision;

    private static void upload(int key, int count, int material, float y) {
        upload(key, 0, count, material, y, 0);
    }

    private static void upload(int key, int sectionY, int count, int material, float y, float offset) {
        var buffer = ByteBuffer.allocateDirect(count * 100).order(ByteOrder.nativeOrder());
        for (int j = 0; j < count; ++j) {
            float x = offset + (j % 6 - 3) * .3f, z = (j / 6 - 3) * .3f;
            for (int i = 0; i < 4; ++i) {
                buffer.putFloat(x + (i == 1 || i == 2 ? .3f : 0));
                buffer.putFloat(y);
                buffer.putFloat(z + (i >= 2 ? .3f : 0));
                buffer.putFloat(.5f).putFloat(.5f).putInt(0xffffff);
            }
            buffer.putInt(material);
        }
        NativeBridge.section(key, sectionY, 0, buffer.flip(), count);
    }

    private static void check(float[] c, int faces, boolean rebuilt, String label) {
        NativeBridge.render(0, 96, 54, c, FLAGS, 4, 0);
        int active = NativeBridge.lightCount();
        long next = NativeBridge.lightRevision();
        if (active != faces || next != revision + (rebuilt ? 1 : 0))
            throw new AssertionError(label + " faces " + active + " revision " + revision + " -> " + next);
        revision = next;
    }

    // An optional capture exercises one geometry-only replacement on
    // every frame. Time from submission to draw, excluding readback.
    private static void movingEntity(SceneSnapshot scene) {
        int width = 640, height = 360;
        int frames = Integer.getInteger("frames", 240);
        if (frames < 1 || frames > 100_000) throw new IllegalArgumentException("Invalid frame count");
        int x = (int)Math.floor((scene.originX + scene.camera[0]) / 16) + 2;
        int z = (int)Math.floor((scene.originZ + scene.camera[2]) / 16) + 1;
        int y = (int)Math.floor(scene.camera[1] / 16) + SceneSnapshot.ENTITY_KEY_Y;
        for (var s : scene.sections)
            if (s.x() == x && s.y() == y && s.z() == z)
                throw new IllegalArgumentException("This capture already uses the test section");
        scene.uploadRealtime();
        float[] camera = scene.camera.clone();
        camera[13] = (float)width / height;
        var q = ByteBuffer.allocateDirect(100).order(ByteOrder.nativeOrder());
        var image = ByteBuffer.allocateDirect(16 * width * height).order(ByteOrder.nativeOrder());
        double[] wall = new double[frames];
        long signature = 0;
        for (int i = -48; i < frames; ++i) {
            long start = System.nanoTime();
            q.clear();
            float dx = 4 + (i & 31) * .125f;
            for (int j = 0; j < 4; ++j)
                q.putFloat(dx + (j == 1 || j == 2 ? 1 : 0)).putFloat(0).putFloat(j >= 2 ? 1 : 0)
                        .putFloat(.5f).putFloat(.5f).putInt(0xffffff);
            NativeBridge.section(x, y, z, q.putInt(0).flip(), 1);
            NativeBridge.renderAt(0, width, height, camera, FLAGS, 12, 0, scene.cameraMedium);
            if (i < 0) continue;
            wall[i] = (System.nanoTime() - start) * 1.e-6;
            NativeBridge.readLinear(image.clear());
            for (int p = 0; p < width*height; p += 17) signature = 31*signature + image.getLong(p*16);
        }
        java.util.Arrays.sort(wall);
        System.out.printf(java.util.Locale.ROOT, "%d lights, %d frames, wall p50 %.4f p95 %.4f ms, signature %016x%n",
                NativeBridge.lightCount(), frames, wall[frames/2], wall[frames*95/100], signature);
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            if (args.length > 0) {
                if (args.length != 1) throw new IllegalArgumentException("Expected an optional capture path");
                movingEntity(SceneSnapshot.load(java.nio.file.Path.of(args[0])));
                return;
            }
            NativeBridge.atlas(1, 1, ByteBuffer.allocateDirect(4).putInt(0, -1));
            float[] c = new float[32];
            c[1] = 3;
            c[4] = -1;
            c[6] = 1;
            c[11] = -1;
            c[12] = .5f;
            c[13] = 16f / 9;
            c[15] = c[18] = -1;
            c[23] = 128;
            c[27] = c[29] = 1;
            revision = NativeBridge.lightRevision();
            upload(0, 36, LAMP, 7);
            check(c, 36, true, "first table");
            check(c, 36, false, "steady view");
            upload(1, 1, 0, 4);
            check(c, 36, false, "unlit section after lamps");
            upload(1, 2, 0, 5);
            check(c, 36, false, "unlit replacement");
            upload(-1, 1, 0, 4);
            check(c, 36, true, "renumbered emitter after insertion");
            upload(-1, 2, 0, 5);
            check(c, 36, false, "unlit replacement before lamps");
            NativeBridge.remove(-1, 0, 0);
            check(c, 36, true, "renumbered emitter after removal");
            upload(1, 1, LAMP, 4);
            check(c, 37, true, "added light");
            upload(1, 1, LAMP, 6);
            check(c, 37, true, "moved light");
            upload(1, 1, 0, 6);
            check(c, 36, true, "removed emission");
            NativeBridge.remove(1, 0, 0);
            check(c, 36, false, "remove unlit section after lamps");
            // Entity batches can store quads well outside the section owning their key.
            upload(6, SceneSnapshot.ENTITY_KEY_Y, 1, LAMP, 6, -90);
            check(c, 37, true, "nearby face in a distant batch");
            NativeBridge.remove(6, SceneSnapshot.ENTITY_KEY_Y, 0);
            check(c, 36, true, "removed entity batch");
            upload(4, 1, LAMP, 7);
            check(c, 36, true, "lamp outside range");
            NativeBridge.tiers(0, 3, 0, 96);
            check(c, 37, true, "expanded range");
            c[0] += 9;
            check(c, 37, true, "moved view");
            NativeBridge.remove(0, 0, 0);
            check(c, 1, true, "back to small table");
            upload(4, 1, 0, 5);
            check(c, 0, true, "no lights left");
            check(c, 0, false, "empty table stays empty");
            System.out.println("PASS light selection after edits, renumbering, range and camera changes");
        } finally {
            NativeBridge.close();
        }
    }
}
