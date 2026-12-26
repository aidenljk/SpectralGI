package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.IntBinaryOperator;

/** Rebuild only complete, unmodified vanilla torch models on the terrain meshing thread.
 * Atlas identity belongs to one stitch. A layer can interleave cells and face directions. */
final class TorchCapture {
    private static final int QUAD = TerrainCodec.QUAD_BYTES;
    private static final int TORCH = 0x98005, SOUL = 0x95005;
    private final int width, height;
    record Sprite(int x, int y, boolean floor, boolean wall) {}
    private final Sprite torch, soul;

    static TorchCapture create(int width, int height, Sprite torch, Sprite soul) {
        if ((torch == null && soul == null) || !Settings.flag("torchFlame", true)) return null;
        return new TorchCapture(width, height, torch, soul);
    }

    private TorchCapture(int width, int height, Sprite torch, Sprite soul) {
        this.width = width;
        this.height = height;
        this.torch = torch;
        this.soul = soul;
    }

    /** Called only while stitching, before publishing Materials. NativeImage pixels are ABGR.
     * Transparent RGB is padding that a mip generator may replace. */
    static boolean stock(String id, int w, int h, IntBinaryOperator pixels) {
        if (w != 16 || h != 16) return false;
        long hash = 0xcbf29ce484222325L;
        for (int v = 0; v < h; ++v) for (int u = 0; u < w; ++u) {
            int rgba = pixels.applyAsInt(u, v);
            hash = (hash ^ (rgba >>> 24 == 0 ? 0 : Integer.toUnsignedLong(rgba))) * 0x100000001b3L;
        }
        return (id.equals("minecraft:block/torch") && hash == 0x9c4a1d903fe30dbaL)
                || (id.equals("minecraft:block/soul_torch") && hash == 0xd487152034bc4227L);
    }

    private Sprite sprite(int material) {
        return material == TORCH ? torch : material == SOUL ? soul : null;
    }

    boolean candidate(int material) { return sprite(material) != null; }

    // The two vanilla templates in sixteenths, starting at the minimum u,v corner.
    // Side quads extend beyond the handle. The wall pivot sits on the supporting block.
    private static final int BASE = 0, TOP = 1, SIDE = 2;
    private static final int[][] SHAPE = {
            {-1, 0, 1, -1, 0,-1,  1, 0,-1,  1, 0, 1},
            {-1,10,-1, -1,10, 1,  1,10, 1,  1,10,-1},
            { 1,16, 8,  1, 0, 8,  1, 0,-8,  1,16,-8},
            {-1,16,-8, -1, 0,-8, -1, 0, 8, -1,16, 8},
            {-8,16, 1, -8, 0, 1,  8, 0, 1,  8,16, 1},
            { 8,16,-1,  8, 0,-1, -8, 0,-1, -8,16,-1}
    };
    private static final float[][][] MODELS = models();

    private static float[][][] models() {
        float[][][] poses = new float[5][6][12];
        float c = (float)Math.cos(Math.PI / 8), s = (float)Math.sin(Math.PI / 8);
        for (int pose = 0; pose < 5; ++pose) for (int face = 0; face < 6; ++face) {
            int[] p = SHAPE[face];
            for (int i = 0; i < 12; i += 3) {
                float x = p[i], y = p[i + 1], z = p[i + 2];
                if (pose != 0) {
                    x = c * p[i] + s * p[i + 1] - 8;
                    y = 3.5f + c * p[i + 1] - s * p[i];
                    for (int k = 1; k < pose; ++k) {
                        float old = x;
                        x = -z;
                        z = old;
                    }
                }
                poses[pose][face][i] = (x + 8) / 16;
                poses[pose][face][i + 1] = y / 16;
                poses[pose][face][i + 2] = (z + 8) / 16;
            }
        }
        return poses;
    }

    // Use the full template, not the centre of the face. A wall base straddles a grid
    // plane, and quantising it to Sodium's 20-bit positions can move its centre across it.
    private static int cell(ByteBuffer q, int at, int rotation, float[] model) {
        int x = Math.round(q.getFloat(at) - model[3 * rotation]);
        int y = Math.round(q.getFloat(at + 4) - model[3 * rotation + 1]);
        int z = Math.round(q.getFloat(at + 8) - model[3 * rotation + 2]);
        if ((x | y | z) < 0 || x > 15 || y > 15 || z > 15) return -1;
        final float epsilon = 2f / 32768;
        for (int v = 0; v < 4; ++v) {
            int i = 3 * ((rotation + v) & 3), a = at + 24 * v;
            if (!(Math.abs(q.getFloat(a) - x - model[i]) <= epsilon
                    && Math.abs(q.getFloat(a + 4) - y - model[i + 1]) <= epsilon
                    && Math.abs(q.getFloat(a + 8) - z - model[i + 2]) <= epsilon)) return -1;
        }
        return x | y << 4 | z << 8;
    }

    // Vanilla insets UV edges by Sprite.getAnimationFrameDelta(). Compact terrain
    // can undo the inset or quantise it to 1/32768 of the atlas.
    private int edge(float actual, int centre, int delta, int size) {
        float inset = centre + delta * (1 - 4f / Math.max(width, height));
        int modes = actual == centre + delta ? 1 : 0;
        if (Math.abs(actual - inset) <= 2 * Math.ulp(inset)) modes |= 2;
        if (actual == Math.round(inset * 32768 / size) * (size / 32768f)) modes |= 4;
        return modes;
    }

    private static final class Group {
        final int pose, color;
        final Sprite sprite;
        final int[] at = new int[6];
        int mask, modes = 7;
        Group(int pose, Sprite sprite, int color) { this.pose = pose; this.sprite = sprite; this.color = color; }
    }
    private static final Group REJECT = new Group(-1, null, 0);

    private boolean collect(Group[] cells, Sprite sprite, ByteBuffer q, int at,
                            ByteBuffer raw, int rgba, int stride) {
        float u = q.getFloat(at + 12) * width - sprite.x, v = q.getFloat(at + 16) * height - sprite.y;
        int face = Math.abs(u - 8) > 2 ? SIDE : v < 10 ? TOP : BASE;
        int cy = face == BASE ? 14 : face == TOP ? 7 : 8, r = face == SIDE ? 8 : 1;
        int rotation = u < 8 ? (v < cy ? 0 : 1) : (v < cy ? 3 : 2);
        // Check the original vertex colour before TerrainCodec strips shade.
        // An unshaded quad has brightness 1, or 0.9 in a darkened dimension.
        int color = raw.getInt(rgba), modes = 7;
        if (color != -1 && color != 0xffe5e5e5) return false;
        for (int i = 0; i < 4; ++i) {
            int corner = (rotation + i) & 3, a = at + 24 * i;
            if (raw.getInt(rgba + i * stride) != color || q.getInt(a + 20) != -1) return false;
            modes &= edge(q.getFloat(a + 12) * width, sprite.x + 8, corner < 2 ? -r : r, width);
            modes &= edge(q.getFloat(a + 16) * height, sprite.y + cy, corner == 0 || corner == 3 ? -r : r, height);
            if (modes == 0) return false;
            int shared = (corner & 1) == 0 ? 12 : 16;
            if (q.getFloat(a + shared) != q.getFloat(at + 24 * ((i + 1) & 3) + shared)) return false;
        }
        for (int pose = sprite.floor ? 0 : 1; pose < (sprite.wall ? 5 : 1); ++pose) {
            for (int f = face; f < (face == SIDE ? 6 : face + 1); ++f) {
                int cell = cell(q, at, rotation, MODELS[pose][f]);
                if (cell < 0) continue;
                Group group = cells[cell];
                if (group == null) cells[cell] = group = new Group(pose, sprite, color);
                if (group.pose != pose || group.sprite != sprite || group.color != color
                        || (group.modes & modes) == 0 || (group.mask & 1 << f) != 0) cells[cell] = REJECT;
                else {
                    group.modes &= modes;
                    group.at[f] = at;
                    group.mask |= 1 << f;
                }
                return true;
            }
        }
        return false;
    }

    /** Called once per candidate layer. No allocations or extra pass on unrelated layers. */
    byte[] rewrite(ByteBuffer q, ByteBuffer raw, int stride, int color) {
        Group[] cells = new Group[4096];
        for (int at = 0; at < q.limit(); at += QUAD) {
            Sprite sprite = sprite(q.getInt(at + 96));
            if (sprite != null && collect(cells, sprite, q, at, raw,
                    raw.position() + 4 * (at / QUAD) * stride + color, stride)) continue;
            int owner = TerrainCodec.ownerCell(q, at);
            if (owner >= 0) cells[owner] = REJECT;
        }

        int count = 0;
        byte[] replace = null;
        for (Group group : cells) {
            if (group == null || group.mask != 63) continue;
            if (replace == null) replace = new byte[q.limit() / QUAD];
            ++count;
            replace[group.at[TOP] / QUAD] = TOP;
            for (int side = SIDE; side < 6; ++side) replace[group.at[side] / QUAD] = SIDE;
        }
        if (count == 0) return q.array();
        int size = Math.addExact(q.limit(), Math.multiplyExact(count, (TorchFlame.HEAD_QUADS - 1) * QUAD));
        ByteBuffer dst = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder());
        int start = 0;
        for (int i = 0; i < replace.length; ++i) if (replace[i] != 0) {
            int at = i * QUAD;
            dst.put(q.array(), start, at - start);
            if (replace[i] == TOP) TorchFlame.head(q, at, dst);
            else TorchFlame.handle(q, at, dst);
            start = at + QUAD;
        }
        dst.put(q.array(), start, q.limit() - start);
        if (dst.hasRemaining()) throw new IllegalStateException("Incomplete torch geometry");
        return dst.array();
    }
}
