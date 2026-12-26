package dev.spectralgi;

import static dev.spectralgi.TerrainColor.encode;
import static dev.spectralgi.TerrainColor.linear;
import java.util.Arrays;

/**
 * One observed chunk. The four levels have 8, 4, 2 and 1 columns on
 * each axis. A column has soil and up to two disconnected solid spans.
 * No biome, block entity or game object survives colour resolution.
 */
final class DistantTile {
    private static final int[] OFFSET = {0, 64, 80, 84};
    static final int LAYERS = 2;
    interface Surface {
        int height(int u, int v);
        int color(int u, int v);
        default int terrain(int i) { return height(i & 15, i >> 4); }
        default int groundColor(int i) { return color(i & 15, i >> 4); }
        default int interior(int i) { return groundColor(i); }
        default long span(int i) { return 0; }
    }

    final int x, z;
    final boolean archived;
    private final short[] height = new short[85];
    private final int[] rgb = new int[85];
    private int[] side;
    private long[] volumes;
    private boolean valid;

    // Quantisation or majority voting at intermediate levels can turn
    // a wide river into land. Keep the original projected areas, heights
    // and linear fluxes separate until each final column is emitted.
    private static final class Footprint {
        int water, land, lake, floor;
        double wr, wg, wb, red, green, blue, r, g, b;

        void reset() {
            water = land = lake = floor = 0;
            wr = wg = wb = red = green = blue = r = g = b = 0;
        }

        void add(Footprint child) {
            water += child.water;
            land += child.land;
            lake += child.lake;
            floor += child.floor;
            wr += child.wr;
            wg += child.wg;
            wb += child.wb;
            red += child.red;
            green += child.green;
            blue += child.blue;
            r += child.r;
            g += child.g;
            b += child.b;
        }

        void sample(int y, int color, Surface surface, int k) {
            if ((color & HorizonTile.WATER) != 0) {
                water++;
                lake += y;
                wr += linear(color >> 16);
                wg += linear(color >> 8);
                wb += linear(color);
                return;
            }
            land++;
            floor += y;
            red += linear(color >> 16);
            green += linear(color >> 8);
            blue += linear(color);
            int wall = surface.interior(k);
            r += linear(wall >> 16);
            g += linear(wall >> 8);
            b += linear(wall);
        }
    }

    // Render and archive workers can reduce independently. No reference
    // to a chunk, world, tile or surface escapes into this storage.
    private static final class Scratch {
        final Footprint[] cells = new Footprint[85];
        final long[] spans = new long[4*LAYERS];
        Scratch() { Arrays.setAll(cells, i -> new Footprint()); }
    }
    private static final ThreadLocal<Scratch> FILTER = ThreadLocal.withInitial(Scratch::new);

    DistantTile(int x, int z, boolean archived, Surface surface) {
        this.x = x;
        this.z = z;
        this.archived = archived;
        Scratch work = FILTER.get();
        for (int level = 0; level < 4; ++level) {
            int width = 8 >> level;
            for (int v = 0; v < width; ++v)
                for (int u = 0; u < width; ++u)
                    reduce(OFFSET[level] + u + width*v, surface, level, u*2, v*2, work);
        }
    }

    // Signed block heights, projected area in original columns and RGB.
    // Zero is empty. The 256th column at the last level needs no successor.
    static long span(int lo, int hi, int color, int area) {
        return (long)lo << 48 | (long)(hi & 65535) << 32 | (long)Math.min(255, area) << 24 | (color & 0xffffff);
    }
    static int base(long span) { return (int)(span >> 48); }
    static int top(long span) { return (short)(span >> 32); }
    static int color(long span) { return (int)span & 0xffffff; }
    private static int area(long span) { return (int)(span >> 24) & 255; }
    private static int average(double r, double g, double b, int count) {
        return encode(r/count) << 16 | encode(g/count) << 8 | encode(b/count);
    }

    private void reduce(int i, Surface surface, int level, int u, int v, Scratch scratch) {
        Footprint s = scratch.cells[i];
        s.reset();
        long[] work = scratch.spans;
        int count = 0;
        for (int j = 0; j < 4; ++j) {
            int a = u + (j & 1), c = v + (j >> 1);
            int k = level == 0 ? a + 16*c : OFFSET[level-1] + a + c*(16 >> level);
            if (level == 0) {
                int y = surface.terrain(k);
                if (y == HorizonTile.EMPTY) continue;
                s.sample(y, surface.groundColor(k), surface, k);
                long volume = surface.span(k);
                if (volume != 0) work[count++] = volume;
            } else {
                s.add(scratch.cells[k]);
                if (volumes == null) continue;
                for (int layer = 0; layer < LAYERS; ++layer) {
                    long volume = volumes[LAYERS*k+layer];
                    if (volume == 0) break;
                    work[count++] = volume;
                }
            }
        }
        if (s.water + s.land == 0) {
            height[i] = HorizonTile.EMPTY;
            return;
        }
        valid = true;
        // Do not drag a lake up a nearby cliff as the camera recedes.
        boolean liquid = s.water > s.land;
        height[i] = (short)Math.round(liquid ? (double)s.lake / s.water : (double)s.floor / s.land);
        rgb[i] = liquid ? HorizonTile.WATER | average(s.wr,s.wg,s.wb,s.water)
                        : average(s.red,s.green,s.blue,s.land);
        int wall = liquid ? rgb[i] : average(s.r,s.g,s.b,s.land);
        if (wall != rgb[i] && side == null) side = rgb.clone();
        if (side != null) side[i] = wall;
        if (count > 0) merge(i, work, count, 2 << level);
    }

    /** Cluster vertically overlapping children before averaging. Empty
     * space above a river stays empty. A narrow roof must cover at least
     * one quarter of the new footprint, measured at the original scale. */
    private void merge(int i, long[] work, int count, int step) {
        Arrays.sort(work, 0, count);
        int used = 0;
        for (int j = 0; j < count;) {
            int end = top(work[j]), mass = 0, lo = 0, hi = 0;
            double r = 0, g = 0, b = 0;
            do {
                long q = work[j++];
                int n = area(q), color = color(q);
                mass += n;
                lo += n*base(q);
                hi += n*top(q);
                r += n*linear(color >> 16);
                g += n*linear(color >> 8);
                b += n*linear(color);
                end = Math.max(end, top(q));
            } while (j < count && base(work[j]) <= end);
            int low = Math.round((float)lo/mass), high = Math.round((float)hi/mass);
            if (mass < step*step/4 || low <= height[i] || high <= low) continue;
            long q = span(low,high,average(r,g,b,mass),Math.min(step*step,mass));
            if (used < LAYERS) work[used++] = q;
            else if (area(q) >= Math.min(area(work[0]),area(work[1]))) {
                if (area(work[0]) <= area(work[1])) work[0] = work[1];
                work[1] = q;
            }
        }
        if (used == 0) return;
        if (volumes == null) volumes = new long[LAYERS*height.length];
        System.arraycopy(work,0,volumes,LAYERS*i,used);
    }

    boolean empty() { return !valid; }
    boolean same(DistantTile other) {
        return other != null && x == other.x && z == other.z && archived == other.archived
                && Arrays.equals(height, other.height) && Arrays.equals(rgb, other.rgb)
                && Arrays.equals(side,other.side) && Arrays.equals(volumes,other.volumes);
    }
    static int index(int level, int u, int v) {
        int shift = level + 1;
        return OFFSET[level] + (u >> shift) + (v >> shift) * (8 >> level);
    }
    int color(int level, int u, int v) { return rgb[index(level, u, v)]; }
    int wall(int i) { return side == null ? rgb[i] : side[i]; }
    long span(int i, int layer) { return volumes == null ? 0 : volumes[LAYERS*i + layer]; }
    float height(int level, int u, int v) { return height(index(level,u,v)); }
    float height(int i) {
        return height[i] - ((rgb[i] & HorizonTile.WATER) == 0 ? 0 : .125f);
    }
}
