package dev.spectralgi;

import java.util.Random;

/** Direct line/column intersections, followed by brute force distances
 * to all corners touching any unsupported chunk. */
public final class TerrainEdgeTest {
    private static void check(boolean pass) {
        if (!pass) throw new AssertionError("Unexpected terrain support");
    }

    private static int expected(boolean[][] a, int x, int z) {
        int n = a.length;
        int near = Math.min(96,16*Math.min(Math.min(x,n-x),Math.min(z,n-z)));
        for (int j = 0; j < n; ++j) for (int i = 0; i < n; ++i) {
            if (a[j][i]) continue;
            int dx = Math.max(0,Math.max(x-i-1,i-x));
            int dz = Math.max(0,Math.max(z-j-1,j-z));
            near = Math.min(near,16*Math.max(dx,dz)+7*Math.min(dx,dz));
        }
        return near;
    }

    private static boolean[][] reached(boolean[][] a) {
        int n=a.length,r=n/2;
        boolean[][] hit=new boolean[n][n];
        if (!a[r][r]) return hit;
        hit[r][r]=true;
        for (int dx : new int[]{1,-1}) for (int dz : new int[]{1,-1})
            for (int transpose=0;transpose<2;++transpose)
                for (int slope=0;slope<=2*r;++slope) for (int x=0;x<r;++x) {
                    double v=(x+.5)*slope/(2*r);
                    int lo=(int)Math.ceil(v-.5),hi=(int)Math.floor(v+.5);
                    int x1=r+dx*(transpose==0?x:lo),z1=r+dz*(transpose==0?lo:x);
                    int x2=r+dx*(transpose==0?x+1:hi),z2=r+dz*(transpose==0?hi:x+1);
                    if (!a[z1][x1]) break;
                    hit[z1][x1]=true;
                    if (lo!=hi && !a[z1][x2] && !a[z2][x1]) break;
                    if (!a[z2][x2]) break;
                    hit[z2][x2]=true;
                }
        return hit;
    }

    // One delayed column immediately outside the game disk can cut off
    // an intact ridge 27 chunks away. Exercise each actual owner in turn.
    private static void cornerHandoff(int cx, int cz, int sign) {
        int x = cx+8, z = cz+sign, r = 40;
        HorizonTile tile = new HorizonTile(x,z);
        for (int v=0; v<16; ++v) for (int u=0; u<16; ++u)
            tile.put(u,v,72,0x716554,0,HorizonTile.EMPTY,0);
        class Near implements DistantGrid.Near {
            int eye = cx-11, quads, floor = Integer.MAX_VALUE, ceiling = Integer.MIN_VALUE;
            public boolean covered(int a, int b) {
                return WorldHorizon.Corner.contains(a-eye,b-cz,8,8)
                        && WorldHorizon.Corner.owned(quads,floor,ceiling);
            }
            public HorizonTile fine(int a, int b) { return quads == 0 ? null : tile; }
        }
        Near near = new Near();
        DistantGrid grid = new DistantGrid(near,(a,b,mesh,n) -> {});
        grid.put(new DistantTile(x,z,false,tile));
        grid.sync(near.eye,cz,64,8);
        check(grid.resident(x,z));
        near.eye = cx;
        check(!WorldHorizon.Corner.contains(8,0,8,8));
        check(WorldHorizon.Corner.contains(8,sign,8,8));
        check(!WorldHorizon.Corner.contains(9,sign,8,8));
        TerrainEdge edge = new TerrainEdge();
        int sample = (r+4*sign)*(2*r+2)+r+27;
        edge.update(cx,cz,r,(a,b) -> a != x || b != z);
        check(edge.values().get(sample) == 0);
        for (int phase : new int[]{0,1,0,2,1}) {
            boolean before = near.covered(x,z);
            near.quads = phase == 2 ? 1 : 0;
            near.floor = phase == 1 ? 64 : Integer.MAX_VALUE;
            near.ceiling = phase == 1 ? 79 : Integer.MIN_VALUE;
            if (before != near.covered(x,z)) grid.invalidate(x,z);
            grid.sync(cx,cz,64,8);
            check(grid.resident(x,z) == (phase == 0));
            edge.update(cx,cz,r,(a,b) -> a != x || b != z || phase != 0 || grid.resident(x,z));
            check(edge.values().get(sample) == 96);
        }
    }

    public static void main(String[] args) {
        cornerHandoff(37,51,-1);
        cornerHandoff(-66,-64,1);
        TerrainEdge edge = new TerrainEdge();
        Random rng = new Random(328484644L);
        for (int r : new int[]{1,9,20,8,17,4}) {
            int n = 2*r+1;
            boolean[][] a = new boolean[n][n];
            int ox = -1840211-r, oz = 612145-r;
            TerrainEdge.Columns loaded = (x,z) -> a[z-oz][x-ox];
            for (int t = 0; t < 12; ++t) {
                for (var row : a) java.util.Arrays.fill(row,true);
                for (int i = 0; i < t; ++i) a[rng.nextInt(n)][rng.nextInt(n)] = false;
                edge.update(ox+r,oz+r,r,loaded);
                check(!edge.update(ox+r,oz+r,r,loaded));
                check(edge.x() == ox && edge.z() == oz && edge.side() == n+1);
                var field = edge.values();
                check(field.isDirect() && field.remaining() == (n+1)*(n+1));
                boolean[][] support = reached(a);
                for (int z = 0; z <= n; ++z) for (int x = 0; x <= n; ++x) {
                    int v = field.get(z*(n+1)+x);
                    if (v != expected(support,x,z)) throw new AssertionError(x+","+z+" at "+r+" got "+v);
                }
                if (t == 0) {
                    check(edge.update(ox+r+1,oz+r,r,(x,z) -> true));
                    edge.reset();
                    check(edge.side() == 0);
                    check(edge.update(ox+r+1,oz+r,r,(x,z) -> true));
                }
            }
        }
        check(edge.update(0,0,100,(x,z) -> true));
        check(edge.side() == 202 && edge.values().get(101*202+101) == 96);
        check(edge.update(0,0,100,(x,z) -> x!=18 || Math.abs(z)>2));
        check(edge.values().get(100*202+150)==0);  // behind the gap
        check(edge.values().get(127*202+150)==96); // supported off-axis
        System.out.println("PASS terrain edge field across gaps, moves, reset and stride changes");
    }
}
