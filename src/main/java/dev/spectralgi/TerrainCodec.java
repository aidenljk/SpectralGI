package dev.spectralgi;

import dev.spectralgi.api.VertexNormals;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** The renderer's terrain ABI, independent of game and renderer classes. All readers finish
 * copying while the owner still holds its native buffer. Only the resulting byte[] escapes. */
public final class TerrainCodec {
    private TerrainCodec() {}
    public static final int QUAD_BYTES = 100;
    private static final int COMPACT_STRIDE = 20;

    /**
     * Stable partition after contact and emitter annotation. All ordinary faces remain in
     * order, followed by the original model runs. This is also the ordering in snapshots.
     * The renderer can choose between a single GAS and shared instances at load time.
     */
    static void groupPanels(ByteBuffer section) {
        int from = section.position(), end = section.limit(), first = end, count = 0;
        // Cutouts using arbitrary names only acquire the leaf bit from the
        // block state in EmitterMedia. Process those pairs in the census
        // itself, before any reordering, preserving the original adjacency.
        int start = from, out = from;
        for (int p = from; p < end; p += QUAD_BYTES) if (BlockMaterial.panel(section.getInt(p+96))) {
            if (!KEEP_BACKS && p > start && duplicateSheet(section, p)) {
                if (out < start) section.put(out, section, start, p - start);
                out += p - start;
                start = p + QUAD_BYTES;
                continue;
            }
            first = Math.min(first,p);
            ++count;
        }
        if (out < start) {
            if (start < end) section.put(out, section, start, end - start);
            end -= start - out;
            section.limit(end);
        }
        int bytes = count*QUAD_BYTES;
        if (count < 8 || first + bytes == end) return;
        byte[] panels = new byte[bytes];
        out = first;
        int stored = 0, run = first;
        for (int p = first; p < end; p += QUAD_BYTES) if (BlockMaterial.panel(section.getInt(p+96))) {
            if (p > run) section.put(out,section,run,p-run);
            out += p-run;
            section.get(p,panels,stored,QUAD_BYTES);
            stored += QUAD_BYTES;
            run = p + QUAD_BYTES;
        }
        if (end > run) section.put(out,section,run,end-run);
        section.put(end-bytes,panels);
    }

    // Compact section builders split one model by layer and culling
    // direction. Gather by matched owner and put its solid supports in
    // baked order. Leave sheets in capture order for the adjacency test.
    // Neither operation changes a single corner, UV or triangle diagonal.
    static final class ModelRuns {
        private long[] keys;
        private int known;

        ModelRuns(int faces) {
            keys = new long[Math.min(256,faces)];
        }

        void add(int index, int cell, int supportOrder) {
            if (known == keys.length)
                keys = java.util.Arrays.copyOf(keys,Math.max(8,known + known/2));
            // Sections carry 12-bit cell IDs. Up to 32768 indexed quads.
            // The original face index breaks ties and preserves sheet order.
            keys[known++] = (long)cell<<48 | (long)supportOrder<<32 | index;
        }

        void gather(ByteBuffer b) {
            if (known == 0) return;
            int from = b.position(), end = b.limit();
            int[] positions = new int[known];
            for (int i=0; i<known; ++i) positions[i] = from + (int)keys[i]*QUAD_BYTES;
            java.util.Arrays.sort(keys,0,known);

            int bytes = known * QUAD_BYTES;
            byte[] sorted = new byte[bytes];
            int last = -1;
            for (int i=0; i<known; ++i) {
                int cell = (int)(keys[i]>>>48);
                int at = from + (int)keys[i]*QUAD_BYTES;
                if (cell != last) b.putInt(at+96,b.getInt(at+96) | BlockMaterial.MODEL_START);
                last = cell;
                b.get(at,sorted,i*QUAD_BYTES,QUAD_BYTES);
            }
            int start = positions[0], out = start;
            for (int at : positions) {
                if (at>start && out!=start) b.put(out,b,start,at-start);
                out += at-start;
                start = at+QUAD_BYTES;
            }
            if (end>start) b.put(out,b,start,end-start);
            b.put(end-bytes,sorted);
        }
    }

    static final boolean KEEP_BACKS = Boolean.getBoolean("spectralgi.keepLeafBacks");

    // A model can supply both windings of an infinitely thin leaf to render
    // with back-face culling. Both traces in this renderer are two-sided.
    // Choose the first winding consistently, including its tangent frame.
    // No positional tolerance. Flipping the diagonal of a bent quad or a
    // non-affine UV chart would change the interpolant and the alpha test.
    private static boolean duplicateSheet(ByteBuffer b, int p) {
        int a = p - QUAD_BYTES;
        if (!BlockMaterial.panel(b.getInt(p + 96))) return false;
        // Keep the start of a new instance. Its opposite winding still
        // duplicates the first face even though only the first is tagged.
        int prior = b.getInt(a + 96), here = b.getInt(p + 96);
        if ((here & BlockMaterial.MODEL_START) != 0 || (prior & ~BlockMaterial.MODEL_START) != here) return false;
        // Vanilla and compact vertex writers can start the two faces on
        // different corners. Compare raw bits in opposite cyclic order.
        int corner = 3;
        while (corner >= 0) {
            int q = p + 24 * corner;
            if (b.getLong(a) == b.getLong(q) && b.getLong(a + 8) == b.getLong(q + 8)
                    && b.getLong(a + 16) == b.getLong(q + 16)) break;
            --corner;
        }
        if (corner < 0) return false;
        int rgba = b.getInt(a + 20);
        for (int i = 1; i < 4; ++i) {
            int s = a + 24 * i, t = p + 24 * ((corner - i) & 3);
            if (b.getInt(s + 20) != rgba) return false;
            for (int k = 0; k < 24; k += 8)
                if (b.getLong(s + k) != b.getLong(t + k)) return false;
        }
        for (int k = a; k < a + 20; k += 4)
            if (!Float.isFinite(b.getFloat(k)) || !Float.isFinite(b.getFloat(k + 48))
                    || (double)b.getFloat(k) + b.getFloat(k + 48)
                    != (double)b.getFloat(k + 24) + b.getFloat(k + 72)) return false;
        return true;
    }

    /** Consume one owned layer after any torch replacements. Keep indices,
     * contacts, residency, recordings and snapshots on the same compact buffer.
     * This runs on the layer builder, once per capture, never on a slot swap. */
    static byte[] singleSheets(byte[] layer) {
        if (layer.length < 2 * QUAD_BYTES) return layer;
        ByteBuffer b = ByteBuffer.wrap(layer).order(ByteOrder.nativeOrder());
        int out = 0, start = 0;
        for (int p = QUAD_BYTES; p < layer.length; p += QUAD_BYTES) {
            if (!duplicateSheet(b, p)) continue;
            if (out != start) System.arraycopy(layer, start, layer, out, p - start);
            out += p - start;
            start = p + QUAD_BYTES;
            p += QUAD_BYTES;
        }
        if (start == 0) return layer;
        if (start < layer.length) System.arraycopy(layer, start, layer, out, layer.length - start);
        return java.util.Arrays.copyOf(layer, layer.length - (start - out));
    }

    @FunctionalInterface public interface Atlas { int material(float u, float v, int fallback); }

    /** Four vertices per face. Position, UV and colour offsets are in bytes. */
    public static byte[] vanilla(ByteBuffer data, int count, int stride, int pos, int uv, int color,
                                 int ordinary, Atlas atlas) {
        return vanilla(data, count, stride, pos, uv, color, ordinary, atlas, null);
    }

    static byte[] vanilla(ByteBuffer data, int count, int stride, int pos, int uv, int color,
                          int ordinary, Atlas atlas, TorchCapture torches) {
        return vanilla(data, count, stride, pos, uv, color, -1, ordinary, atlas, torches);
    }

    /** Normal is the byte offset of a signed XYZ triplet, or -1.
     * Only uncoloured solids and cutouts with authored variation can
     * surrender the tint word. Preserve every other face byte for byte. */
    public static byte[] vanilla(ByteBuffer data, int count, int stride, int pos, int uv, int color,
                                 int normal, int ordinary, Atlas atlas) {
        return vanilla(data, count, stride, pos, uv, color, normal, ordinary, atlas, null);
    }

    static byte[] vanilla(ByteBuffer data, int count, int stride, int pos, int uv, int color,
                          int normal, int ordinary, Atlas atlas, TorchCapture torches) {
        if (stride < 20 || pos < 0 || pos > stride - 12 || uv < 0 || uv > stride - 8 || color > stride - 4
                || normal < -1 || normal > stride - 3)
            throw new IllegalArgumentException("Unexpected terrain format");
        return decode(data, count, stride, pos, uv, color, normal, ordinary, atlas, false, torches);
    }

    private static boolean varyingNormals(ByteBuffer data, int start, int stride, float[] p) {
        // The common flat face takes this short path without allocations.
        short xy = data.getShort(start);
        byte z = data.get(start + 2);
        boolean varied = false;
        for (int i = 1; i < 4; ++i) {
            int q = start + i * stride;
            if (data.getShort(q) != xy || data.get(q + 2) != z) {
                varied = true;
                break;
            }
        }
        if (!varied) return false;
        // Both triangles use corners 0 and 2. Inward, absent or degenerate
        // data on either triangle keeps the entire original flat face.
        for (int k = 1; k <= 2; ++k) {
            int a = k * 3, b = a + 3;
            float ax = p[a]-p[0], ay = p[a+1]-p[1], az = p[a+2]-p[2];
            float bx = p[b]-p[0], by = p[b+1]-p[1], bz = p[b+2]-p[2];
            float nx = ay*bz-az*by, ny = az*bx-ax*bz, nz = ax*by-ay*bx;
            for (int i = 0; i < 3; ++i) {
                int q = start + (i == 0 ? 0 : k+i-1) * stride;
                if (!(data.get(q)*nx + data.get(q+1)*ny + data.get(q+2)*nz > 0.f)) return false;
            }
        }
        return true;
    }

    /** Sodium 0.6.13 / 0.8.15 compact terrain only. The two 10-bit slices encode a 20-bit
     * position per axis. Undo the inward UV bias before locating the sprite. No lightmap, AO
     * or material IDs from the rasterizer become paths or emission masks. */
    public static byte[] compact(ByteBuffer data, int ordinary, Atlas atlas) {
        return compact(data, ordinary, atlas, null);
    }

    static byte[] compact(ByteBuffer data, int ordinary, Atlas atlas, TorchCapture torches) {
        if (data.remaining() % (4*COMPACT_STRIDE) != 0)
            throw new IllegalArgumentException("Expected complete compact quads");
        return decode(data, data.remaining() / (4*COMPACT_STRIDE), COMPACT_STRIDE, 0, 12, 8, -1, ordinary, atlas, true, torches);
    }
    private static float coord(int high, int low, int axis) {
        int shift = axis * 10;
        int q = ((high >>> shift & 1023) * 1024) + (low >>> shift & 1023);
        return (q - 262144) / 32768f;
    }
    private static float tex(int word) {
        int corrected = (word & 32767) + ((word & 32768) == 0 ? -1 : 1);
        return corrected / 32768f;
    }
    private static byte[] decode(ByteBuffer data, int count, int stride, int pos, int uv, int col, int normal,
                                 int ordinary, Atlas atlas, boolean compact, TorchCapture torches) {
        if (count < 0 || (long)count * stride * 4 > data.remaining())
            throw new IllegalArgumentException("Incomplete terrain buffer");
        byte[] bytes = new byte[Math.multiplyExact(count, QUAD_BYTES)];
        ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        ByteBuffer in = data.duplicate().order(ByteOrder.nativeOrder());
        float[] p = new float[12], u = new float[4], v = new float[4];
        int[] colors = new int[4];
        int candidates = 0;
        for (int q = 0, base = in.position(); q < count; ++q, base += 4 * stride) {
            float sumU = 0, sumV = 0;
            boolean chromatic = false;
            int brightest = 0;
            for (int i = 0; i < 4; ++i) {
                int at = base + i * stride;
                if (compact) {
                    int high = in.getInt(at), low = in.getInt(at + 4), st = in.getInt(at + 12);
                    for (int axis = 0; axis < 3; ++axis) p[3*i + axis] = coord(high, low, axis);
                    u[i] = tex(st);
                    v[i] = tex(st >>> 16);
                } else {
                    p[3*i] = in.getFloat(at + pos);
                    p[3*i+1] = in.getFloat(at + pos + 4);
                    p[3*i+2] = in.getFloat(at + pos + 8);
                    u[i] = in.getFloat(at + uv);
                    v[i] = in.getFloat(at + uv + 4);
                }
                sumU += u[i];
                sumV += v[i];
                int rgba = col < 0 ? -1 : in.getInt(at + col);
                colors[i] = rgba;
                int r = rgba & 255, g = (rgba >>> 8) & 255, b = (rgba >>> 16) & 255;
                chromatic |= r != g || r != b;
                int c = colors[brightest];
                if (r + g + b > (c & 255) + ((c >>> 8) & 255) + ((c >>> 16) & 255)) brightest = i;
            }
            int tint = 0xffffff;
            if (chromatic) {
                float shade = faceShade(p);
                int c = colors[brightest];
                tint = channel(c & 255, shade) | channel((c >>> 8) & 255, shade) << 8 | channel((c >>> 16) & 255, shade) << 16;
            }
            int material = atlas.material(sumU * .25f, sumV * .25f, ordinary);
            if ((material & 0xf9ff) == 0x104 && !unitFace(p)) material |= BlockMaterial.LEAF_MESH;
            int kind = material & 255;
            if (kind == 5 && torches != null && torches.candidate(material)) ++candidates;
            boolean medium = kind == 1 || kind == 2 || kind == 3 || kind == 6;
            boolean smooth = normal >= 0 && !chromatic && VertexNormals.canAttach(material)
                    && (colors[0] & colors[1] & colors[2] & colors[3]) >>> 24 == 255
                    && varyingNormals(in, base + normal, stride, p);
            if (smooth) material = VertexNormals.material(material);
            for (int i = 0; i < 4; ++i) {
                out.putFloat(p[i*3]).putFloat(p[i*3+1]).putFloat(p[i*3+2]);
                out.putFloat(u[i]).putFloat(v[i]);
                if (smooth) {
                    int at = base + normal + i * stride;
                    out.putInt(VertexNormals.pack(in.get(at), in.get(at+1), in.get(at+2)));
                } else out.putInt((medium ? 0xff000000 : colors[i] & 0xff000000) | tint);
            }
            // Water media absorb according to their biome tint (sRGB, R in the high byte).
            if (material == 3 && chromatic)
                material |= ((tint & 255) << 16 | (tint & 0xff00) | (tint >>> 16) & 255) << 8;
            out.putInt(material);
        }
        return candidates < 6 || col < 0 ? bytes : torches.rewrite(out.flip(), in, stride, col);
    }

    // A procedural canopy assumes a complete unit cube. Half sheets, inset panels, crossed
    // planes and deformed quads already describe the actual surface. Match both terrain layouts.
    static boolean unitFace(float[] p) {
        final float epsilon = 2f / 32768;
        int fixed = 0, corners = 0;
        for (int i = 0; i < 3; i++) {
            int origin = Math.round(p[i]);
            if (Math.abs(p[i] - origin) > epsilon) return false;
            int step = 0;
            for (int k = 1; k < 4; k++) {
                float d = p[3*k+i] - origin;
                if (Math.abs(d) <= epsilon) continue;
                int offset = Math.round(d);
                if (Math.abs(offset) != 1 || Math.abs(d-offset) > epsilon || (step != 0 && step != offset)) return false;
                step = offset;
                corners |= 1 << (3*k + i);
            }
            if (step == 0) fixed++;
        }
        if (fixed != 1) return false;
        int a = corners >> 3 & 7, b = corners >> 6 & 7, c = corners >> 9 & 7;
        return Integer.bitCount(a) == 1 && Integer.bitCount(c) == 1 && a != c && b == (a | c);
    }

    @FunctionalInterface public interface Tint {
        // Local block coordinates. -1 leaves the captured surface unmodified.
        int rgb(int x, int y, int z, boolean water);
    }

    /**
     * The raster layers contain directional lighting and often AO. A fluid top
     * can be emitted twice with opposite winding and identical baked colour.
     * Query its actual medium before packing for transport. For dyed terrain
     * this is restricted to known biome-coloured sprites by the caller.
     */
    public static void restoreTints(ByteBuffer section, Tint source) {
        if (section.remaining() % QUAD_BYTES != 0)
            throw new IllegalArgumentException("Expected complete packed quads");
        ByteBuffer quads = section.duplicate().order(ByteOrder.nativeOrder());
        for (int at = quads.position(); at < quads.limit(); at += QUAD_BYTES)
            restoreTint(quads, at, quads.getInt(at + 96) & 255, source);
    }

    static void restoreTint(ByteBuffer quads, int at, int kind, Tint source) {
        restoreTint(quads, at, kind, source, -1);
    }

    static void restoreTint(ByteBuffer quads, int at, int kind, Tint source, int modelCell) {
        boolean water = kind == 3;
        if (!water) {
            if (kind != 0 && kind != 4) return;
            if ((quads.getInt(at + 20) & 0xffffff) == 0xffffff) return;
        }
        int cell = modelCell >= 0 ? modelCell : ownerCell(quads, at, water);
        if (cell < 0) return;
        int rgb = source.rgb(cell & 15, cell >> 4 & 15, cell >> 8, water);
        if (rgb < 0) return;
        int abgr = Integer.reverseBytes(rgb) >>> 8;
        for (int i = at + 20; i < at + 96; i += 24)
            quads.putInt(i, (quads.getInt(i) & 0xff000000) | abgr);
        if (water) quads.putInt(at + 96, 3 | rgb << 8);
    }

    /** Best estimate of the local cell of a terrain quad in a little-endian
     *  buffer. Returns x | (y << 4) | (z << 8), or -1 for a centre outside
     *  the section. The position of the input buffer is not changed. */
    public static int ownerCell(ByteBuffer quads, int at) {
        ByteBuffer b = quads.order() == ByteOrder.LITTLE_ENDIAN ? quads : quads.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        return ownerCell(b, at, (b.getInt(at + 96) & 255) == 3);
    }

    private static int ownerCell(ByteBuffer b, int at, boolean water) {
        int x = owner(b, at, 0, water), y = owner(b, at, 1, water), z = owner(b, at, 2, water);
        if ((x | y | z) < 0 || x > 15 || y > 15 || z > 15) return -1;
        return x | (y << 4) | (z << 8);
    }

    // Fluid vertices already lie inside their voxel. An ordinary block face
    // on an integer plane belongs to the block behind its outward normal.
    private static int owner(ByteBuffer b, int at, int a, boolean water) {
        int o = at + a * 4;
        float p = (b.getFloat(o) + b.getFloat(o + 24) + b.getFloat(o + 48) + b.getFloat(o + 72)) * .25f;
        if (!water && p == Math.floor(p)) {
            int u = at + ((a + 1) % 3) * 4, v = at + ((a + 2) % 3) * 4;
            float du = b.getFloat(u + 48) - b.getFloat(u), dv = b.getFloat(v + 48) - b.getFloat(v);
            float tu = b.getFloat(u + 72) - b.getFloat(u + 24), tv = b.getFloat(v + 72) - b.getFloat(v + 24);
            if (du * tv > dv * tu) return (int)p - 1;
        }
        return (int)Math.floor(p);
    }

    /** Vanilla directional shade for axis-aligned faces; 1 for diagonal (unshaded cross) quads. */
    private static float faceShade(float[] p) {
        float ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
        float bx = p[9] - p[0], by = p[10] - p[1], bz = p[11] - p[2];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float length = (float)Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (length < 1e-9f) return 1;
        nx = Math.abs(nx / length); float y = ny / length; nz = Math.abs(nz / length);
        if (Math.abs(y) > .99f) return y > 0 ? 1 : .5f;
        if (nz > .99f) return .8f;
        if (nx > .99f) return .6f;
        return 1;
    }

    private static int channel(int value, float shade) {
        return Math.min(255, Math.round(value / shade));
    }

}
