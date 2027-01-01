package dev.spectralgi;

import java.nio.ByteBuffer;

/**
 * Match a baked face at an integer translation. The centre of a twig can
 * lie outside its block or the section. It only indexes the candidates.
 * Material assignment also requires all four corners, the UV chart and
 * the block at the translated origin. Geometry is never snapped.
 */
final class CanopyFaces {
    interface Cells { Object leafBlock(int cell); }

    static final int SUPPORT = 4096;
    static final int ORDER_SHIFT = 13;
    private static final int LIMIT = 32768;
    // Allow the section writer's float addition and the compact 15-bit
    // fractions. This tolerance is never used to merge geometry or UVs.
    private static final float EPS = 1.5f / 32768;
    private static final int SIDE = 16, MASK = SIDE - 1;
    private record Face(Object block, float[] data, float x, float y, float z, int role) {}
    private record Link(Face face, Link next) {}
    private final Link[] buckets = new Link[SIDE*SIDE*SIDE];
    private int count;
    private long[] solidUV;

    // Sodium may promote completely opaque twig faces into its solid
    // buffer. Filter those lookups by one vertex UV before reading any
    // positions. The full four-corner test still decides membership.
    private static int uv(float x) { return (int)Math.floor(x*256.f); }
    private static int uvSlot(int u,int v) { return (u&255) | (v&255)<<8; }
    boolean maybeSupport(ByteBuffer b,int p) {
        if (solidUV == null) return false;
        int i = uvSlot(uv(b.getFloat(p+12)), uv(b.getFloat(p+16)));
        return (solidUV[i>>>6] & (1L << (i&63))) != 0;
    }

    private static int bin(float x) { return (int)Math.floor(x * SIDE + .5f); }
    private static int key(int x, int y, int z) {
        return (x & MASK) + SIDE*((y & MASK) + SIDE*(z & MASK));
    }
    boolean full() { return count >= LIMIT; }
    int size() { return count; }
    boolean empty() { return count == 0; }

    // Baked block vertices carry XYZ, colour, UV, light and normal.
    void add(Object block, int[] packed, boolean support) {
        if (full() || packed.length != 32 || block == null) return;
        float[] v = new float[20];
        float x = 0, y = 0, z = 0;
        for (int i = 0; i < 4; ++i) {
            for (int j = 0; j < 5; ++j) {
                float f = Float.intBitsToFloat(packed[8*i + (j < 3 ? j : j+1)]);
                if (!Float.isFinite(f) || Math.abs(f)>8) return;
                v[5*i+j] = f;
            }
            x += v[5*i]*.25f;
            y += v[5*i+1]*.25f;
            z += v[5*i+2]*.25f;
        }
        if (support) {
            if (solidUV == null) solidUV = new long[1024];
            for (int i=0; i<20; i+=5)
                for (int a=uv(v[i+3]-EPS); a<=uv(v[i+3]+EPS); ++a)
                    for (int b=uv(v[i+4]-EPS); b<=uv(v[i+4]+EPS); ++b) {
                        int k = uvSlot(a,b);
                        solidUV[k>>>6] |= 1L << (k&63);
                    }
        }
        Face face = new Face(block, v, x, y, z,
                support ? SUPPORT | (count+1)<<ORDER_SHIFT : 0);
        // Include both buckets at a quantisation tie. Cost stays at the
        // model, the per-hit lookup only needs one list.
        for (int a = bin(x-EPS); a <= bin(x+EPS); ++a)
            for (int b = bin(y-EPS); b <= bin(y+EPS); ++b)
                for (int c = bin(z-EPS); c <= bin(z+EPS); ++c) {
                    int k = key(a,b,c);
                    buckets[k] = new Link(face, buckets[k]);
                }
        ++count;
    }

    private static boolean same(float[] v, int i, ByteBuffer b, int p, int x, int y, int z) {
        return Math.abs(v[i] + x - b.getFloat(p)) <= EPS
                && Math.abs(v[i+1] + y - b.getFloat(p+4)) <= EPS
                && Math.abs(v[i+2] + z - b.getFloat(p+8)) <= EPS
                && Math.abs(v[i+3] - b.getFloat(p+12)) <= EPS
                && Math.abs(v[i+4] - b.getFloat(p+16)) <= EPS;
    }

    private static boolean matches(Face f, ByteBuffer b, int p, int x, int y, int z) {
        for (int i=0; i<4; ++i) {
            if (!same(f.data, 5*i, b,p,x,y,z) ||
                !same(f.data, 5*((i+2)&3), b,p+48,x,y,z)) continue;
            int a = 5*((i+1)&3), c = 5*((i+3)&3);
            if ((same(f.data,a,b,p+24,x,y,z) && same(f.data,c,b,p+72,x,y,z)) ||
                (same(f.data,c,b,p+24,x,y,z) && same(f.data,a,b,p+72,x,y,z))) return true;
        }
        return false;
    }

    private static float centre(ByteBuffer b, int p) {
        return (b.getFloat(p)+b.getFloat(p+24)+b.getFloat(p+48)+b.getFloat(p+72))*.25f;
    }

    int find(ByteBuffer b, int p, Cells cells) {
        if (empty()) return -1;
        float x = centre(b,p), y = centre(b,p+4), z = centre(b,p+8);
        for (Link l = buckets[key(bin(x),bin(y),bin(z))]; l != null; l = l.next) {
            Face f = l.face;
            int a = Math.round(x-f.x), d = Math.round(y-f.y), c = Math.round(z-f.z);
            if ((a | d | c) < 0 || a > 15 || d > 15 || c > 15 || !matches(f,b,p,a,d,c)) continue;
            int cell = a | d<<4 | c<<8;
            if (cells.leafBlock(cell) == f.block) return cell | f.role;
        }
        return -1;
    }
}
