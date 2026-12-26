package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** A group is one OptiX instance. The surface spans 64 blocks horizontally and
 * uses absolute Y, so the geometry is independent of the floating origin. */
final class DistantMesh {
    static final int GROUP = 4;
    private static final int SIZE = HorizonTile.SIZE, EMPTY = HorizonTile.EMPTY;
    private DistantMesh() {}

    interface Boundary {
        HorizonTile fine(int x, int z);

        /** The one-block sample against which the fine mesh clipped its
         * edge, if any. The supplied coordinates belong to the fine tile
         * and the adjacent, now reduced tile respectively. */
        default HorizonTile clippedBy(int x, int z, int nx, int nz) { return null; }
    }

    /** Level -1 means no reduced mesh. A fine tile can still supply a seam. */
    interface Grid extends Boundary {
        int level(int x, int z);
        DistantTile tile(int x, int z);
    }

    // At most 64 cells and 112 shared interior edges, each with at
    // most five faces (ten endpoints between two columns). A one-block
    // seam has up to four coarse pieces and seven fine pieces: intersect
    // two pairs of solids, split at two facade depths and remove two
    // roofs. Even 64 such strips fit (64*5 + 112*5 + 64*11 <= 1920).
    static ByteBuffer staging() { return staging(false); }
    static ByteBuffer staging(boolean packed) {
        int surfaces = 1 + 2*DistantTile.LAYERS;
        int faces = (64*5 + 64)*surfaces;
        return ByteBuffer.allocateDirect(GROUP*GROUP*faces*stride(packed)).order(ByteOrder.nativeOrder());
    }
    private static int stride(boolean packed) { return packed ? 16 : TerrainCodec.QUAD_BYTES; }

    /** Only the live upload uses the short form. Captures, conformance
     * tests and the offline renderer keep the ordinary 100-byte quad.
     * Corners are already patch-relative, including fine seam edges. */
    private record Faces(ByteBuffer out, boolean packed) {
        void face(int color, int dir, int x, int z, int w, float lo, float hi) {
            if (packed) {
                // native/live/landscape.h. Byte lanes are always numeric
                // shifts in native order. Do not round the 1/8 water line.
                assert x>=0 && x<=64 && z>=0 && z<=64 && w>0 && w<=16;
                out.putInt(x | z<<8 | w<<16 | dir<<24).putFloat(lo).putFloat(hi).putInt(color);
                return;
            }
            float h = hi-lo;
            switch (dir) {
                case 0 -> HorizonTile.quad(out,color,x,lo,z, 0,0,w, 0,h,0);
                case 1 -> HorizonTile.quad(out,color,x,lo,z, 0,h,0, 0,0,w);
                case 2 -> HorizonTile.quad(out,color,x,lo,z, 0,h,0, w,0,0);
                case 3 -> HorizonTile.quad(out,color,x,lo,z, w,0,0, 0,h,0);
                case 4 -> HorizonTile.quad(out,color,x,lo,z, 0,0,w, w,0,0);
                case 5 -> HorizonTile.quad(out,color,x,lo,z, w,0,0, 0,0,w);
                default -> throw new AssertionError("landscape direction");
            }
        }
        void wall(int color, int side, int x, int z, int step, int w, float lo, float hi) {
            face(color,side,x + (side==1?step:0),z + (side==3?step:0),w,lo,hi);
        }
    }

    /** Reused for all edges in the group. The ground extends down only
     * to a known neighbour. A roof has a real underside even at the edge. */
    private static final class Column {
        float ground;
        int side, count;
        final long[] layers = new long[DistantTile.LAYERS];

        void read(DistantTile t, int level, int u, int v) {
            int k = DistantTile.index(level,u,v);
            ground = t.height(k);
            side = t.wall(k);
            count = 0;
            while (count < layers.length && (layers[count] = t.span(k,count)) != 0) count++;
        }
        void read(HorizonTile t, int u, int v) {
            count = 0;
            if (t == null) { ground = EMPTY; return; }
            ground = t.soilLevel(u,v);
            int cap = t.crownHeight(u,v);
            if (cap != EMPTY) layers[count++] = DistantTile.span(t.crownBase(u,v),cap,0,1);
        }

        void sides(Faces out, Column other, int dir, int x, int z, int step, int width) {
            if (other.ground != EMPTY && other.ground < ground)
                other.subtract(out,side,dir,x,z,step,width,other.ground,ground);
            for (int i = 0; i < count; i++) {
                long span = layers[i];
                other.subtract(out,DistantTile.color(span),dir,x,z,step,width,
                        Math.max(other.ground,DistantTile.base(span)),DistantTile.top(span));
            }
        }

        // Recover only the part the fine mesh omitted. Against an unknown
        // tile it emitted the full crown and no soil. Against a cached tile
        // it clipped both layers to the old solid intervals, even when the
        // new, reduced representation no longer contains those solids.
        void seam(Faces out, HorizonTile tile, int u, int v, HorizonTile old,
                  int a, int b, int dir, int x, int z, int step) {
            float floor = old == null ? EMPTY : old.soilLevel(a,b);
            int cap = old == null ? EMPTY : old.crownHeight(a,b);
            for (int layer = 0; layer < (old == null ? 1 : 2); ++layer) {
                boolean upper = layer != 0;
                float lo = upper ? Math.max(ground,tile.crownBase(u,v)) : ground;
                float hi = upper ? tile.crownHeight(u,v) : tile.soilLevel(u,v);
                if (lo >= hi) continue;
                int face = tile.wallColor(u,v,upper,false), inside = tile.wallColor(u,v,upper,true);
                if (!upper && floor == EMPTY) {
                    facade(out,face,inside,dir,x,z,step,lo,hi,hi);
                    continue;
                }
                if (floor > lo) facade(out,face,inside,dir,x,z,step,lo,Math.min(hi,floor),hi);
                if (cap > lo) facade(out,face,inside,dir,x,z,step,
                        Math.max(lo,old.crownBase(a,b)),Math.min(hi,cap),hi);
            }
        }

        private void facade(Faces out, int face, int inside, int dir, int x, int z, int step,
                            float lo, float hi, float top) {
            float split = top - HorizonTile.SURFACE_DEPTH;
            if (face != inside && lo < split) {
                subtract(out,inside,dir,x,z,step,1,lo,Math.min(split,hi));
                lo = split;
            }
            if (lo < hi) subtract(out,face,dir,x,z,step,1,lo,hi);
        }

        private void subtract(Faces out, int color, int dir, int x, int z, int step, int width, float lo, float hi) {
            for (int i = 0; i < count && lo < hi; ++i) {
                int base = DistantTile.base(layers[i]);
                if (base >= hi) break;
                if (lo < base) out.wall(color,dir,x,z,step,width,lo,base);
                lo = Math.max(lo,DistantTile.top(layers[i]));
            }
            if (lo < hi) out.wall(color,dir,x,z,step,width,lo,hi);
        }
    }

    static int write(ByteBuffer out, Grid grid, int originX, int originZ) {
        return write(out,grid,originX,originZ,false);
    }
    static int write(ByteBuffer data, Grid grid, int originX, int originZ, boolean packed) {
        Faces out = new Faces(data.clear(),packed);
        Column current = new Column(), next = new Column();
        for (int j = 0; j < GROUP; ++j) for (int i = 0; i < GROUP; ++i) {
            int x = originX + i, z = originZ + j;
            int level = grid.level(x, z);
            if (level < 0) continue;
            DistantTile tile = grid.tile(x, z);
            int step = 2 << level;
            for (int v = 0; v < SIZE; v += step) for (int u = 0; u < SIZE; u += step) {
                current.read(tile,level,u,v);
                if (current.ground == EMPTY) continue;
                int left = i*SIZE + u, front = j*SIZE + v;
                out.face(tile.color(level,u,v),4,left,front,step,current.ground,current.ground);
                for (int k = 0; k < current.count; ++k) {
                    long roof = current.layers[k];
                    int color = DistantTile.color(roof);
                    out.face(color,4,left,front,step,DistantTile.top(roof),DistantTile.top(roof));
                    out.face(color,5,left,front,step,DistantTile.base(roof),DistantTile.base(roof));
                }
                for (int side = 0; side < 4; ++side) {
                    int a = u + (side == 0 ? -1 : side == 1 ? step : 0);
                    int b = v + (side == 2 ? -1 : side == 3 ? step : 0);
                    if ((a | b) >= 0 && a < SIZE && b < SIZE) {
                        next.read(tile,level,a,b);
                        current.sides(out,next,side,left,front,step,step);
                    } else {
                        edge(out,grid,x,z,a,b,
                                current,next,side,left,front,step);
                    }
                }
            }
        }
        int count = data.position() / stride(packed);
        data.flip();
        return count;
    }

    private static void edge(Faces out, Grid grid, int cx, int cz, int a, int b,
                             Column current, Column next, int side, int left, int front, int step) {
        int x = cx+(a>>4), z = cz+(b>>4), u = a&15, v = b&15;
        int level = grid.level(x,z);
        DistantTile coarse = level < 0 ? null : grid.tile(x,z);
        HorizonTile fine = level < 0 ? grid.fine(x,z) : null;
        HorizonTile old = fine == null ? null : grid.clippedBy(x,z,cx,cz);
        int width = fine != null ? 1 : coarse == null ? step : Math.min(step,2 << level);
        for (int start = 0; start < step; start += width) {
            int dx = side < 2 ? 0 : start, dz = start - dx;
            if (coarse != null) next.read(coarse,level,u+dx,v+dz);
            else next.read(fine,u+dx,v+dz);
            current.sides(out,next,side,left+dx,front+dz,step,width);
            if (fine != null) {
                int back = (side & 1) == 0 ? -step : step;
                current.seam(out,fine,u+dx,v+dz,old,
                        Math.clamp(a,0,15)+dx,Math.clamp(b,0,15)+dz,side^1,
                        left+dx+(side < 2 ? back : 0),front+dz+(side < 2 ? 0 : back),step);
            }
        }
    }

}
