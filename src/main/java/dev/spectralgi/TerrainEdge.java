package dev.spectralgi;

import java.nio.ByteBuffer;

/** Camera-side distance to the end of the installed terrain, in blocks.
 * A radial range loses a whole wedge of valid distant hits at a gap or an
 * oblique edge. Sample on chunk corners so even a single missing column
 * has zero support along all four sides, including at negative coordinates.
 * No height, material or extra terrain is inferred from this field. */
final class TerrainEdge {
    interface Columns { boolean present(int x, int z); }

    private int x0, z0, side;
    private byte[] mask = new byte[0], visible = new byte[0], distance = new byte[0];
    private ByteBuffer staging;

    void reset() { side = 0; }

    int x() { return x0; }
    int z() { return z0; }
    int side() { return side; }
    ByteBuffer values() { return staging; }

    boolean update(int cx, int cz, int radius, Columns columns) {
        if (radius < 1 || radius > 100) throw new IllegalArgumentException("invalid terrain radius");
        int n = 2 * radius + 2;
        int x = cx - radius, z = cz - radius;
        boolean changed = side != n || x0 != x || z0 != z;
        if (distance.length < n*n) {
            distance = new byte[n*n];
            mask = new byte[n*n];
            visible = new byte[n*n];
            staging = ByteBuffer.allocateDirect(n*n);
        }
        // The last column and row have no chunks. Never read those entries
        // after changing stride or reusing a larger allocation.
        for (int j = 0; j < n-1; ++j) {
            for (int i = 0; i < n-1; ++i) {
                int k = j*n+i;
                byte v = (byte)(columns.present(x+i,z+j) ? 1 : 0);
                changed |= mask[k] != v;
                mask[k] = v;
            }
        }
        if (!changed) return false;
        x0 = x;
        z0 = z;
        side = n;

        // Stored chunks can form islands behind holes in the save. Only
        // keep ground connected to the camera by at least one straight,
        // uninterrupted strip of installed columns. Cover the perimeter
        // at half-chunk spacing. The work is bounded by O(radius²) and
        // independent of how wide a wedge was clipped by the old ranges.
        java.util.Arrays.fill(visible,0,n*n,(byte)0);
        int center = radius*(n+1);
        if (mask[center] != 0) {
            visible[center] = 1;
            for (int slope = -2*radius; slope <= 2*radius; ++slope) {
                int s = slope < 0 ? -1 : 1;
                int d = Math.abs(slope);
                trace(center,radius,1,s*n,d);
                trace(center,radius,-1,s*n,d);
                trace(center,radius,n,s,d);
                trace(center,radius,-n,s,d);
            }
        }

        // Chamfer distance on the corner grid. 16,23 approximate the axial
        // and diagonal spacing in blocks. The inset is at most 64 blocks.
        java.util.Arrays.fill(distance, 0, n*n, (byte)0);
        for (int j = 1; j < n-1; ++j) {
            for (int i = 1; i < n-1; ++i) {
                int k = j*n+i;
                if ((visible[k] & visible[k-1] & visible[k-n] & visible[k-n-1]) == 0) continue;
                distance[k] = (byte)Math.min(96, sweep(k,-1,-n));
            }
        }
        for (int j = n-2; j > 0; --j) {
            for (int i = n-2; i > 0; --i) {
                int k = j*n+i;
                if (distance[k] > 16) distance[k] = (byte)Math.min(distance[k],sweep(k,1,n));
            }
        }
        staging.clear().put(distance,0,n*n).flip();
        return true;
    }

    // Grid traversal from the camera chunk centre. Crossings of the
    // two families of grid lines compare exactly by cross multiplication.
    // Do not advance through two opposing holes touching at a corner.
    private void trace(int at, int r, int major, int minor, int slope) {
        int a = slope, b = 2*r;
        for (int count = 0; count < r;) {
            if (a == b && mask[at+major] == 0 && mask[at+minor] == 0) return;
            boolean along = a <= b;
            if (b <= a) {
                at += minor;
                b += 4*r;
            }
            if (along) {
                at += major;
                a += 2*slope;
                ++count;
            }
            if (mask[at] == 0) return;
            visible[at] = 1;
        }
    }

    private int sweep(int k, int dx, int dz) {
        int a = Math.min(distance[k+dx], distance[k+dz]);
        int b = Math.min(distance[k+dz+1], distance[k+dz-1]);
        return Math.min(a+16,b+23);
    }
}
