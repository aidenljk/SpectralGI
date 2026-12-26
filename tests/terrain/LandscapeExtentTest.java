package dev.spectralgi;

import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Camera coverage from a cropped, incomplete landscape. No game dependencies. */
public final class LandscapeExtentTest {
    private static void require(boolean b, String why) { if (!b) throw new AssertionError(why); }

    private static void fill(SceneSnapshot scene, int cx, int cz) {
        for (int z = -10; z <= 10; z++) for (int x = -10; x <= 10; x++) {
            if (x == 7 && z == 0) continue;
            int y = Math.abs(x) <= 3 && Math.abs(z) <= 3 ? 5 : SceneSnapshot.HORIZON_KEY_Y;
            scene.sections.add(new SceneSnapshot.Section(cx + x, y, cz + z, 1, null));
        }
    }

    private static float[] ring(int cx, int cz) {
        SceneSnapshot scene = new SceneSnapshot();
        scene.camera = Environment.from(scene.camera).sky(true, 2).snapshot();
        scene.camera[0] = 8.25f;
        scene.camera[1] = 625;
        scene.camera[2] = 8;
        scene.originX = cx * 16.0;
        scene.originZ = cz * 16.0;
        fill(scene, cx, cz);
        require(scene.fitLandscape(), "no coverage");
        final int enabled = 32768;
        require(((int) scene.camera[32] & enabled) != 0, "missing flag");
        float[] d = Arrays.copyOfRange(scene.camera, 104, 128);
        require(d[0] == 103.75f && d[1] == d[0] && d[23] == d[0], "hole across seam");
        require(d[12] == 168.25f && d[6] == 168f && d[18] == 168f, "square extent");
        require(scene.camera[52] == d[0], "lower bound");
        // Filled by a partial 4x4 group at local tile (3,0). A vertical wall does not cover it.
        ByteBuffer bytes = ByteBuffer.allocateDirect(200).order(ByteOrder.nativeOrder());
        HorizonTile.quad(bytes, 0xFFFFFF, 48, 12, 0, 0, 2, 0, 0, 0, 16);
        scene.sections.add(new SceneSnapshot.Section(cx + 4, SceneSnapshot.LANDSCAPE_KEY_Y, cz, 1, bytes));
        bytes.flip();
        scene.fitLandscape();
        require(bytes.position() == 0 && scene.camera[104] == d[0], "wall counted as land");
        bytes.position(100).limit(200);
        HorizonTile.quad(bytes, 0xFFFFFF, 48, 14, 0, 0, 0, 8, 8, 0, 0);
        bytes.flip();
        scene.sections.set(scene.sections.size()-1,
                new SceneSnapshot.Section(cx+4, SceneSnapshot.LANDSCAPE_KEY_Y, cz, 2, bytes));
        scene.fitLandscape();
        require(scene.camera[104] == 167.75f && bytes.position() == 0, "missed partial group");
        scene.sections.clear();
        require(!scene.fitLandscape() && ((int)scene.camera[32] & enabled) == 0, "stale extent");
        return d;
    }

    public static void main(String[] args) {
        require(Arrays.equals(ring(0,0),ring(-1874000,1830001)), "lost world precision");
        float[] legacy = new float[32];
        var frame = Environment.from(legacy);
        float[] original = frame.snapshot();
        for (float v : new float[]{0, -1, 66536, Float.NaN, Float.POSITIVE_INFINITY}) {
            float[] ranges = new float[24];
            Arrays.fill(ranges,64);
            ranges[23] = v;
            try { frame.landscape(ranges); throw new AssertionError("invalid extent"); }
            catch (IllegalArgumentException expected) {
                require(Arrays.equals(original, frame.snapshot()), "partial range update");
            }
        }
        System.out.println("PASS fit, close, crop and rebase landscape extents");
    }
}
