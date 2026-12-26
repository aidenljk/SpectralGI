package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.BitSet;
import java.util.function.IntPredicate;

/**
 * A distant 16x16 column at block resolution. The lower surface and a
 * canopy, bridge or overhang are separate, including the air between them.
 * The packed quads use the ordinary scene format, including in a headless capture.
 */
final class HorizonTile implements DistantTile.Surface {
    static final int SIZE = 16, EMPTY = -32768;
    static final int WATER = 1 << 24, SURFACE_DEPTH = 2;
    private static final int N = SIZE * SIZE;
    private static final int HORIZON = 8;
    private final int[] ground = new int[N], top = new int[N], bottom = new int[N];
    private final int[] soil = new int[N], crown = new int[N];
    // Two colours for the exposed wall of each layer. In particular a
    // grass top must not paint the cliff underneath it green. The stored
    // coarser surface and its reflectance integral still use the tops.
    private final int[] facade = new int[4*N];
    // The single-surface fallback uses the land under a high bridge.
    // For volumetric reduction preserve structural roofs separately from
    // foliage, including lower decks that are close to the ground.
    private final BitSet lowerSurface = new BitSet();
    private final BitSet structure = new BitSet();
    private int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
    final int x, z;

    HorizonTile(int x, int z) {
        this.x = x;
        this.z = z;
        Arrays.fill(ground, EMPTY);
        Arrays.fill(top, EMPTY);
    }

    /** Probe at most one section of solid roof. A single air pocket is
     * insufficient to demote a hillside to a detached layer. Heights are
     * exclusive at the top. Never inspect a cell below the dimension. */
    static int underside(int height, int bottom, IntPredicate air) {
        int stop = Math.max(bottom + 1, height - SIZE - 1);
        for (int y = height - 2; y >= stop; --y) {
            if (air.test(y)) return air.test(y - 1) ? y + 1 : height;
        }
        return height;
    }

    static boolean useLower(int base, int floor) {
        return floor != EMPTY && base - floor >= SIZE;
    }

    void overhang(int u, int v, int floor, int rgb, int base, int height, int surface) {
        put(u, v, floor, rgb, base, height, surface);
        if (height > base && floor != EMPTY && base > floor) structure.set(u + v * SIZE);
        if (useLower(base, floor)) lowerSurface.set(u + v * SIZE);
    }

    void put(int u, int v, int floor, int rgb, int base, int height, int leaves) {
        int i = u + v * SIZE;
        ground[i] = floor;
        soil[i] = rgb;
        facade[i] = facade[i+2*N] = rgb;
        facade[i+N] = facade[i+3*N] = leaves;
        if (floor != EMPTY) {
            low = Math.min(low, floor - 1);
            high = Math.max(high, floor - 1);
        }
        if (height > base && height > floor) {
            top[i] = height;
            bottom[i] = Math.max(base, floor);
            crown[i] = leaves;
            low = Math.min(low, base);
            high = Math.max(high, height - 1);
        }
    }

    void wall(int u, int v, boolean upper, int surface, int interior) {
        int i = u + v*SIZE + (upper ? N : 0);
        facade[i] = surface;
        facade[i+2*N] = interior;
    }

    /** Average actual top colours in linear space, independent of the camera projection. */
    private final double[] sum = new double[4];
    void reflectance(double[] totals) {
        if (sum[3] == 0 && !empty()) integrateTop();
        for (int i = 0; i < 4; ++i) totals[i] += sum[i];
    }

    private void integrateTop() {
        for (int i = 0; i < N; ++i) {
            int color = top[i] != EMPTY ? crown[i] : soil[i];
            if (top[i] == EMPTY && ground[i] == EMPTY) continue;
            for (int ch = 0; ch < 3; ++ch) {
                sum[ch] += TerrainColor.linear(color >> (16 - 8 * ch));
            }
            sum[3]++;
        }
    }

    @Override public int height(int u, int v) {
        int i = u + v * SIZE;
        return top[i] == EMPTY || lowerSurface.get(i) ? ground[i] : top[i];
    }

    @Override public int color(int u, int v) {
        int i = u + v * SIZE;
        return top[i] == EMPTY || lowerSurface.get(i) ? soil[i] : crown[i];
    }

    float soilLevel(int u, int v) {
        int i = u + v * SIZE;
        return level(ground[i], soil[i]);
    }
    int wallColor(int u, int v, boolean upper, boolean interior) {
        return facade[u + v * SIZE + (upper ? N : 0) + (interior ? 2*N : 0)];
    }
    @Override public int terrain(int i) { return structure.get(i) || top[i] == EMPTY ? ground[i] : top[i]; }
    @Override public int groundColor(int i) { return structure.get(i) || top[i] == EMPTY ? soil[i] : crown[i]; }
    @Override public int interior(int i) { return facade[i + (structure.get(i) || top[i] == EMPTY ? 2 : 3)*N]; }
    @Override public long span(int i) {
        return structure.get(i) ? DistantTile.span(bottom[i], top[i], crown[i], 1) : 0;
    }
    int crownBase(int u, int v) { return bottom[u + v * SIZE]; }
    int crownHeight(int u, int v) { return top[u + v * SIZE]; }

    boolean empty() { return high == Integer.MIN_VALUE; }
    boolean overlaps(int min, int max) { return high >= min && low <= max; }
    boolean outside(int min, int max) { return low < min || high > max; }
    boolean same(HorizonTile b) {
        return b != null && x == b.x && z == b.z && Arrays.equals(ground, b.ground)
                && Arrays.equals(soil, b.soil) && Arrays.equals(top, b.top)
                && Arrays.equals(bottom, b.bottom) && Arrays.equals(crown, b.crown)
                && Arrays.equals(facade,b.facade) && lowerSurface.equals(b.lowerSurface) && structure.equals(b.structure);
    }

    interface Neighbours { HorizonTile get(int x, int z); }

    // Adjacent foliage can cut a horizontal band out of a side. The two solid
    // intervals against two neighbouring intervals leave at most three visible
    // pieces per direction. Clipping the exact vertical slab can split one
    // more interval. Also allow two tops and one canopy underside.
    // A surface-to-rock transition can split at most one visible piece
    // per layer and direction, even after clipping and canopy removal.
    static ByteBuffer staging() { return ByteBuffer.allocateDirect(N * (19 + 2*4) * 100).order(ByteOrder.nativeOrder()); }

    private final int[] used = new int[SIZE];

    int write(ByteBuffer out, Neighbours tiles) {
        return write(out, tiles, Integer.MAX_VALUE, Integer.MIN_VALUE);
    }

    // Only omit the portion of a column covered by the exact mesh. A single
    // treetop across the vertical boundary must not suppress an entire hillside.
    int write(ByteBuffer out, Neighbours tiles, int min, int max) {
        out.clear();
        if (!outside(min, max)) { out.flip(); return 0; }
        for (int layer = 0; layer < 2; layer++) {
            boolean upper = layer != 0;
            int[] heights = upper ? top : ground, colors = upper ? crown : soil;
            Arrays.fill(used, 0);
            for (int i = 0; i < N; ++i) {
                int y = heights[i], color = colors[i];
                if (y == EMPTY) continue;
                int u = i % SIZE, v = i / SIZE;
                int left = u, front = v;
                float h = level(y, color);
                if ((y - 1 < min || y - 1 > max) && (used[v] & (1 << u)) == 0) {
                    int w = 1, d = 1;
                    while (u + w < SIZE && heights[i + w] == y && colors[i + w] == color &&
                            (used[v] & (1 << (u + w))) == 0) w++;
                    int strip = ((1 << w) - 1) << u;
                    search: while (v + d < SIZE) {
                        if ((used[v + d] & strip) != 0) break;
                        for (int k = i + d * SIZE; k < i + d * SIZE + w; k++)
                            if (heights[k] != y || colors[k] != color) break search;
                        ++d;
                    }
                    for (int k = 0; k < d; k++) used[v + k] |= strip;
                    quad(out, color, left, h, front, 0, 0, d, w, 0, 0);
                }
                if (upper && bottom[i] > ground[i] && (bottom[i] < min || bottom[i] > max))
                    quad(out, color, left, bottom[i], front, 1, 0, 0, 0, 0, 1);
                for (int side = 0; side < 4; ++side) {
                    int a = u + (side == 0 ? -1 : side == 1 ? 1 : 0);
                    int b = v + (side == 2 ? -1 : side == 3 ? 1 : 0);
                    HorizonTile next = this;
                    if (a < 0 || b < 0 || a >= SIZE || b >= SIZE)
                        next = tiles.get(x + Math.floorDiv(a, SIZE), z + Math.floorDiv(b, SIZE));
                    // An unknown neighbour is not a cliff down to sea level.
                    if (next == null && !upper) continue;
                    int k = Math.floorMod(a, SIZE) + Math.floorMod(b, SIZE) * SIZE;
                    float lo = upper ? bottom[i] : EMPTY;
                    if (next != null && next.ground[k] != EMPTY)
                        lo = Math.max(lo, level(next.ground[k], next.soil[k]));
                    if (lo == EMPTY || lo >= h) continue;
                    // Remove the *intersection* with the neighbouring crown, even
                    // when it is entirely contained in this side. No hidden faces.
                    if (next != null && next.top[k] > lo && next.bottom[k] < h) {
                        if (lo < next.bottom[k])
                            writeWall(out, i+layer*N, side, left, front, h, lo, next.bottom[k], min, max);
                        lo = next.top[k];
                    }
                    if (lo < h) writeWall(out, i+layer*N, side, left, front, h, lo, h, min, max);
                }
            }
        }
        int count = out.position() / 100;
        out.flip();
        return count;
    }

    private void writeWall(ByteBuffer out, int i, int side, int left, int front, float top,
                           float lo, float hi, int min, int max) {
        // Both pieces of a wall broken up by an adjacent crown must refer
        // to the original top, including the part below the crown.
        int surface = facade[i], interior = facade[i+2*N];
        float split = top - SURFACE_DEPTH;
        if (surface != interior && lo < split) {
            clippedSide(out, interior, side, left, front, lo, Math.min(split, hi), min, max);
            lo = split;
        }
        if (lo < hi) clippedSide(out, surface, side, left, front, lo, hi, min, max);
    }

    private static void clippedSide(ByteBuffer out, int color, int side, int left, int front,
                                    float lo, float hi, int min, int max) {
        if (max < min) { side(out, color, side, left, front, lo, hi); return; }
        if (lo < min) side(out, color, side, left, front, lo, Math.min(min, hi));
        if (hi > max + 1) side(out, color, side, left, front, Math.max(max + 1, lo), hi);
    }

    private static void side(ByteBuffer out, int color, int side, int left, int front, float lo, float h) {
        switch (side) {
            case 0 -> quad(out, color, left, lo, front, 0, 0, 1, 0, h - lo, 0);
            case 1 -> quad(out, color, left + 1, lo, front, 0, h - lo, 0, 0, 0, 1);
            case 2 -> quad(out, color, left, lo, front, 0, h - lo, 0, 1, 0, 0);
            case 3 -> quad(out, color, left, lo, front + 1, 1, 0, 0, 0, h - lo, 0);
        }
    }

    static float level(int height, int rgb) { return (rgb & WATER) != 0 ? height - .125f : height; }
    static void quad(ByteBuffer out, int rgb, float x, float y, float z, float ax, float ay, float az,
                     float bx, float by, float bz) {
        int rgba = 0xff000000 | (rgb & 255) << 16 | (rgb & 0xff00) | (rgb >>> 16 & 255);
        vertex(out, x, y, z, rgba);
        vertex(out, x + ax, y + ay, z + az, rgba);
        vertex(out, x + ax + bx, y + ay + by, z + az + bz, rgba);
        vertex(out, x + bx, y + by, z + bz, rgba);
        out.putInt(HORIZON | ((rgb & WATER) != 0 ? 256 : 0));
    }
    private static void vertex(ByteBuffer out, float x, float y, float z, int rgba) {
        out.putFloat(x).putFloat(y).putFloat(z).putFloat(0).putFloat(0).putInt(rgba);
    }
}
