package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** The renderer's terrain ABI, independent of game and renderer classes. All readers finish
 * copying while the owner still holds its native buffer. Only the resulting byte[] escapes. */
public final class TerrainCodec {
    private TerrainCodec() {}
    public static final int QUAD_BYTES = 100;
    private static final int COMPACT_STRIDE = 20;

    @FunctionalInterface public interface Atlas { int material(float u, float v, int fallback); }

    /** Four vertices per face. Position, UV and colour offsets are in bytes. */
    public static byte[] vanilla(ByteBuffer data, int count, int stride, int pos, int uv, int color,
                                 int ordinary, Atlas atlas) {
        return vanilla(data, count, stride, pos, uv, color, ordinary, atlas, null);
    }

    static byte[] vanilla(ByteBuffer data, int count, int stride, int pos, int uv, int color,
                          int ordinary, Atlas atlas, TorchCapture torches) {
        if (stride < 20 || pos < 0 || pos > stride - 12 || uv < 0 || uv > stride - 8 || color > stride - 4)
            throw new IllegalArgumentException("Unexpected terrain format");
        return decode(data, count, stride, pos, uv, color, ordinary, atlas, false, torches);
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
        return decode(data, data.remaining() / (4*COMPACT_STRIDE), COMPACT_STRIDE, 0, 12, 8, ordinary, atlas, true, torches);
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
    private static byte[] decode(ByteBuffer data, int count, int stride, int pos, int uv, int col,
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
            int kind = material & 255;
            if (kind == 5 && torches != null && torches.candidate(material)) ++candidates;
            boolean medium = kind == 1 || kind == 2 || kind == 3 || kind == 6;
            for (int i = 0; i < 4; ++i) {
                out.putFloat(p[i*3]).putFloat(p[i*3+1]).putFloat(p[i*3+2]);
                out.putFloat(u[i]).putFloat(v[i]);
                out.putInt((medium ? 0xff000000 : colors[i] & 0xff000000) | tint);
            }
            // Water media absorb according to their biome tint (sRGB, R in the high byte).
            if (material == 3 && chromatic)
                material |= ((tint & 255) << 16 | (tint & 0xff00) | (tint >>> 16) & 255) << 8;
            out.putInt(material);
        }
        return candidates < 6 || col < 0 ? bytes : torches.rewrite(out.flip(), in, stride, col);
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
        boolean water = kind == 3;
        if (!water) {
            if (kind != 0 && kind != 4) return;
            if ((quads.getInt(at + 20) & 0xffffff) == 0xffffff) return;
        }
        int cell = ownerCell(quads, at, water);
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
