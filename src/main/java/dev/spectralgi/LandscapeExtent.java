package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.BitSet;

/**
 * Radius of complete terrain for a still. It can differ from the live client's radius after
 * an edit, a teleport, a change of detail or the capture's face budget being exhausted.
 * This works entirely on the packed triangles and can also be used on a saved scene.
 */
final class LandscapeExtent {
    static final int SECTORS = 24;
    private static final int LIMIT = 96, PAD = LIMIT + 1, SIDE = 2 * PAD + 1;
    private static final double TO_SECTOR = SECTORS / (2 * Math.PI);
    private static final double HALF_DIAGONAL = Math.sqrt(128);
    private final BitSet present = new BitSet(SIDE * SIDE);
    private final int chunkX, chunkZ;
    private final double x, z;
    private boolean outer;

    LandscapeExtent(double x, double z) {
        this.x = x;
        this.z = z;
        chunkX = (int)Math.floor(x / 16);
        chunkZ = (int)Math.floor(z / 16);
    }

    private void mark(int a, int b) {
        int i = a - chunkX + PAD, j = b - chunkZ + PAD;
        if (i >= 0 && j >= 0 && i < SIDE && j < SIDE) present.set(i + j * SIDE);
    }

    void add(SceneSnapshot.Section section) {
        if (section.count() == 0) return;
        int y = section.y();
        if (y == SceneSnapshot.LANDSCAPE_KEY_Y) {
            // A group can be only partially resident. Count its horizontal faces,
            // ignoring vertical seam walls that can lie in an adjacent empty chunk.
            ByteBuffer data = section.quads().duplicate().order(ByteOrder.nativeOrder());
            int seen = 0;
            for (int i = 0; i < section.count() && seen != 0xffff; i++) {
                int p = data.position() + i * TerrainCodec.QUAD_BYTES;
                float h = data.getFloat(p + 4);
                if (data.getFloat(p + 28) != h || data.getFloat(p + 76) != h) continue;
                int u = (int)Math.floor((data.getFloat(p) + data.getFloat(p + 48)) / 32);
                int v = (int)Math.floor((data.getFloat(p + 8) + data.getFloat(p + 56)) / 32);
                if ((u | v) < 0 || u >= 4 || v >= 4 || (seen & (1 << (u + 4*v))) != 0) continue;
                seen |= 1 << (u + 4*v);
                mark(section.x() + u, section.z() + v);
                outer = true;
            }
        } else if (y == SceneSnapshot.HORIZON_KEY_Y || Math.abs((long)y) < SceneSnapshot.ENTITY_KEY_Y / 2) {
            mark(section.x(), section.z());
            outer |= y == SceneSnapshot.HORIZON_KEY_Y;
        }
    }

    // Bound both endpoints of every angular interval touched by an empty
    // chunk. Linear interpolation on the GPU can never bridge a missing strip.
    float[] ranges() {
        if (!outer) return null;
        float[] out = new float[SECTORS];
        Arrays.fill(out, LIMIT * 16);
        for (int k = present.nextClearBit(0); k < SIDE * SIDE; k = present.nextClearBit(k + 1)) {
            int i = k % SIDE - PAD, j = k / SIDE - PAD;
            double dx = (chunkX + i) * 16.0 + 8 - x;
            double dz = (chunkZ + j) * 16.0 + 8 - z;
            double near = Math.hypot(Math.max(0, Math.abs(dx) - 8), Math.max(0, Math.abs(dz) - 8));
            if (near >= LIMIT * 16) continue;
            // The camera can be in air above a cave or a gap in a capture.
            // Preserve the innermost 16 metres, even there.
            if (near < 16) {
                Arrays.fill(out, 16);
                break;
            }
            double a = Math.atan2(dz, dx) * TO_SECTOR;
            double width = Math.asin(HALF_DIAGONAL / Math.hypot(dx, dz)) * TO_SECTOR;
            int lo = (int)Math.floor(a - width), hi = (int)Math.ceil(a + width);
            for (int n = lo; n <= hi; n++) {
                int sector = (n + SECTORS) % SECTORS;
                out[sector] = Math.min(out[sector], (float)near);
            }
        }
        return out;
    }
}
