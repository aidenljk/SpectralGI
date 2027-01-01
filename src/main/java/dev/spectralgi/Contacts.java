package dev.spectralgi;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Faces shared by two adjacent transmissive blocks. The game draws one quad per block on such a face
 * (stained glass of two colours, glass against ice), exactly coplanar, and a ray meets either of them.
 * The tracer has to treat the two as ONE interface between two media, so each quad is told the medium
 * of the block beyond it: the kind and the three colour bytes of that block's material word, written
 * into the four vertex alpha bytes (contactOf() in pathtrace.cu). Unmarked quads keep alpha 255, which
 * is not a medium kind. Water never takes part: vanilla insets fluid faces by 0.001 block.
 */
public final class Contacts {
    private Contacts() {}

    /** The axis-aligned faces of the transmissive blocks of one section, in section-local coordinates. */
    public static final class Index {
        private int count, sides, boundaryLights;
        private int[] offset = new int[16], axis = new int[16], medium = new int[16];
        private float[] box = new float[5 * 16];        // plane, then low and high along the two other axes
        private final HashMap<Integer, ArrayList<Integer>> cells = new HashMap<>();

        /** Whether a face lies on a boundary of the section: 2*axis is the low side, 2*axis+1 the high side. */
        public boolean touches(int side) { return (sides >> side & 1) != 0; }

        // The light table samples the fluid just beyond the emitter. This data lives in the
        // world, not in the neighbour's transmissive index, so keep those updates conservative.
        boolean samplesFluid(int side) { return (boundaryLights >> side & 1) != 0; }

        /** Will any of our encoded medium words actually change if this adjacent section changes?
         * Use the same candidate order, tolerances, local precedence and partial-face rules as mark.
         * The partner face need not itself lie within 1e-4 of its own section boundary.
         */
        boolean changesAcross(int side, Index before, Index after) {
            if (before == after || !touches(side)) return false;
            boolean high = (side & 1) != 0;
            for (int i = 0; i < count; ++i) {
                if (axis[i] != side / 2) continue;
                float plane = box[5*i];
                if (high ? plane <= 16 - 1e-4f : plane >= 1e-4f) continue;
                float adjacent = high ? plane - 16 : plane + 16;
                int oldWord = before == null ? 0 : partner(this, i, before, adjacent);
                int newWord = after == null ? 0 : partner(this, i, after, adjacent);
                if (oldWord != newWord && partner(this, i, this, plane) == 0) return true;
            }
            return false;
        }
    }

    private static boolean same(int a, int b) { return (a & 255) == (b & 255) && ((a & 255) != 2 || a == b); }

    private static int cell(int axis, float plane, float low0, float high0, float low1, float high1) {
        return axis | (Math.round(plane * 16) + 16) << 2 | ((int)Math.floor(.5f * (low0 + high0)) & 31) << 12
                | ((int)Math.floor(.5f * (low1 + high1)) & 31) << 17;
    }

    /** Adds `count` packed quads read at the position of `quads`; `base` is their byte offset in the section's upload. */
    public static void add(Index index, ByteBuffer quads, int count, int base) {
        float[] low = new float[3], high = new float[3];
        for (int q = 0, p = quads.position(); q < count; ++q, p += SectionMesh.QUAD_BYTES) {
            int material = quads.getInt(p + 96), kind = material & 255;
            if (kind == 5) {
                // EmitterMedia offsets a face centre by 0.05 along its normal.
                for (int a = 0; a < 3; ++a) {
                    int x = p + 4 * a;
                    double centre = .25 * ((double)quads.getFloat(x) + quads.getFloat(x + 24)
                            + quads.getFloat(x + 48) + quads.getFloat(x + 72));
                    if (centre <= .051) index.boundaryLights |= 1 << (2 * a);
                    if (centre >= 15.949) index.boundaryLights |= 2 << (2 * a);
                }
                continue;
            }
            if (kind != 1 && kind != 2 && kind != 3 && kind != 6) continue;
            for (int a = 0; a < 3; ++a) { low[a] = Float.MAX_VALUE; high[a] = -Float.MAX_VALUE; }
            for (int v = 0; v < 4; ++v) for (int a = 0; a < 3; ++a) {
                float x = quads.getFloat(p + 24 * v + 4 * a);
                low[a] = Math.min(low[a], x); high[a] = Math.max(high[a], x);
            }
            int flat = -1, flats = 0;
            for (int a = 0; a < 3; ++a) if (high[a] - low[a] < 1e-4f) { flat = a; ++flats; }
            if (flats != 1) continue;
            int i = index.count++, u = (flat + 1) % 3, w = (flat + 2) % 3;
            if (i == index.offset.length) {
                index.offset = java.util.Arrays.copyOf(index.offset, 2 * i);
                index.axis = java.util.Arrays.copyOf(index.axis, 2 * i);
                index.medium = java.util.Arrays.copyOf(index.medium, 2 * i);
                index.box = java.util.Arrays.copyOf(index.box, 10 * i);
            }
            index.offset[i] = base + q * SectionMesh.QUAD_BYTES;
            index.axis[i] = flat;
            index.medium[i] = kind == 1 || kind == 6 ? kind : material;     // glass and ice carry no colour
            index.box[5*i] = low[flat];
            index.box[5*i+1] = low[u]; index.box[5*i+2] = high[u]; index.box[5*i+3] = low[w]; index.box[5*i+4] = high[w];
            index.cells.computeIfAbsent(cell(flat, low[flat], low[u], high[u], low[w], high[w]), k -> new ArrayList<>(2)).add(i);
            if (low[flat] < 1e-4f) index.sides |= 1 << 2 * flat;
            if (low[flat] > 16 - 1e-4f) index.sides |= 2 << 2 * flat;
        }
    }

    /**
     * Writes the medium beyond every shared face into `upload`, which holds the section's quads from its
     * position on. neighbours: the sections at -x, +x, -y, +y, -z, +z (entries may be null).
     */
    public static void mark(ByteBuffer upload, Index own, Index[] neighbours) {
        int start = upload.position();
        for (int i = 0; i < own.count; ++i) {
            float plane = own.box[5*i];
            int contact = partner(own, i, own, plane);
            if (contact == 0 && neighbours != null && (plane < 1e-4f || plane > 16 - 1e-4f)) {
                // On a section boundary the other block's quad belongs to the neighbouring section.
                boolean high = plane > 8;
                Index other = neighbours[2 * own.axis[i] + (high ? 1 : 0)];
                if (other != null) contact = partner(own, i, other, high ? plane - 16 : plane + 16);
            }
            if (contact != 0)
                for (int v = 0; v < 4; ++v) upload.put(start + own.offset[i] + 24 * v + 23, (byte)(contact >>> 8 * v));
        }
    }

    private static int partner(Index a, int i, Index b, float plane) {
        float low0 = a.box[5*i+1], high0 = a.box[5*i+2], low1 = a.box[5*i+3], high1 = a.box[5*i+4];
        ArrayList<Integer> candidates = b.cells.get(cell(a.axis[i], plane, low0, high0, low1, high1));
        if (candidates == null) return 0;
        for (int j : candidates) {
            if ((a == b && j == i) || same(a.medium[i], b.medium[j]) || Math.abs(b.box[5*j] - plane) > 1e-4f) continue;
            // The other block's face has to cover this one (block faces are whole unit squares).
            if (b.box[5*j+1] > low0 + 1e-3f || b.box[5*j+2] < high0 - 1e-3f
                    || b.box[5*j+3] > low1 + 1e-3f || b.box[5*j+4] < high1 - 1e-3f) continue;
            return b.medium[j];
        }
        return 0;
    }
}