package dev.spectralgi;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/** No Minecraft or GPU required. Check geometry by oriented surface area. */
public final class DistantMeshTest {
    private static final int BROWN = 0x7d422b, WATER = HorizonTile.WATER | 0x204070;
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    private static HorizonTile flat(int x, int z, int height, int rgb) {
        HorizonTile t = new HorizonTile(x,z);
        for (int v=0;v<16;++v) for (int u=0;u<16;++u)
            t.put(u,v,height,rgb,0,HorizonTile.EMPTY,0);
        return t;
    }

    private static DistantTile reduced(HorizonTile t, boolean archived) {
        return new DistantTile(t.x,t.z,archived,t);
    }

    private record Key(int x, int z) {}
    private static final class TestGrid implements DistantMesh.Grid, DistantGrid.Near, DistantGrid.Upload {
        final Map<Key,DistantTile> tiles = new HashMap<>();
        final Map<Key,Integer> levels = new HashMap<>();
        final Map<Key,HorizonTile> fine = new HashMap<>();
        final Map<Key,Integer> resident = new HashMap<>();
        double top, wall, x, z, water;
        int calls;
        HorizonTile neighbour;
        public HorizonTile clippedBy(int x,int z,int nx,int nz) {
            return neighbour!=null && neighbour.x==nx && neighbour.z==nz ? neighbour : null;
        }
        public int level(int x, int z) { return levels.getOrDefault(new Key(x,z),-1); }
        public DistantTile tile(int x, int z) { return tiles.get(new Key(x,z)); }
        public HorizonTile fine(int x, int z) { return fine.get(new Key(x,z)); }
        public boolean covered(int x, int z) { return fine(x,z) != null; }
        void add(HorizonTile t, int lod) {
            if (lod < 0) fine.put(new Key(t.x,t.z),t);
            else {
                tiles.put(new Key(t.x,t.z),reduced(t,false));
                levels.put(new Key(t.x,t.z),lod);
            }
        }
        @Override public void put(int x, int z, ByteBuffer data, int count) {
            check((x & 3) == 0 && (z & 3) == 0,"unaligned");
            ++calls;
            if (count == 0) {
                check(resident.remove(new Key(x,z)) != null,"spurious deletion");
                return;
            }
            resident.put(new Key(x,z),count);
            check(data.remaining() == count*100,"invalid ABI");
            for (int i=0;i<count*100;i+=100) {
                int m = data.getInt(i+96);
                check(m==8 || m==(8|256),"bad material");
                float ux = data.getFloat(i+24)-data.getFloat(i);
                float uy = data.getFloat(i+28)-data.getFloat(i+4);
                float uz = data.getFloat(i+32)-data.getFloat(i+8);
                float vx = data.getFloat(i+72)-data.getFloat(i);
                float vy = data.getFloat(i+76)-data.getFloat(i+4);
                float vz = data.getFloat(i+80)-data.getFloat(i+8);
                float nx = uy*vz-uz*vy, ny = uz*vx-ux*vz, nz = ux*vy-uy*vx;
                check(ny>=0 && Math.abs(nx)+ny+Math.abs(nz)>0,"degenerate face");
                for (int v=i;v<i+96;v+=24) {
                    float a = data.getFloat(v), b = data.getFloat(v+8);
                    check(a>=0 && b>=0 && a<=64 && b<=64,"position");
                }
                top+=ny;
                wall+=Math.abs(nx)+Math.abs(nz);
                this.x+=nx;
                this.z+=nz;
                if (m!=8) water+=ny;
            }
        }
    }

    static void seams() {
        ByteBuffer b = DistantMesh.staging();
        for (int axis=0;axis<=1;axis++) for (int l=0;l<=3;l++) for (int r=-1;r<=3;r++)
            for (int h:new int[]{59,67}) {
                var g=new TestGrid();
                g.add(flat(-1,-1,63,WATER),l);
                g.add(flat(-1+axis,-axis,h,BROWN),r);
                int n = DistantMesh.write(b,g,-4,-4);
                g.put(-4,-4,b,n);
                if (r>=0) {
                    int x=-4*(1-axis), z=-4*axis;
                    n = DistantMesh.write(b,g,x,z);
                    g.put(x,z,b,n);
                }
                check(g.top == (r<0 ? 256 : 512) && g.water == 256,"top ownership");
                double side = (62.875-h)*16;
                check(g.wall == Math.abs(side) && g.x == axis*side && g.z == (1-axis)*side,
                        "seam winding or area at "+axis+" "+l+" "+r+" "+h);
            }
    }

    // Count both owners of the same physical edge. A dormant one-block
    // neighbour may have clipped a crown, or already exposed the cliff.
    private static void edgeArea(ByteBuffer out, int axis, int plane, float[] totals) {
        int other = 8-axis;
        for (int i=0; i<out.limit(); i+=100) {
            if (out.getFloat(i+axis)!=plane || out.getFloat(i+48+axis)!=plane) continue;
            float h = out.getFloat(i+52)-out.getFloat(i+4);
            float a = h*(out.getFloat(i+48+other)-out.getFloat(i+other));
            float normal = out.getFloat(i+28)>out.getFloat(i+4) ? 1 : -1;
            totals[0] += a;
            totals[1] += a*normal*(axis==0 ? 1 : -1);
            if (out.getInt(i+20)==0xff999999) totals[2] += a;
            if (out.getInt(i+20)==0xff777777) totals[3] += a;
        }
    }

    static void cachedEdges() {
        ByteBuffer detail=HorizonTile.staging(), outer=DistantMesh.staging();
        for (int dir=0; dir<4; ++dir) for (int level=0; level<4; ++level)
            for (boolean cached : new boolean[]{true,false}) for (int scene=0; scene<4; ++scene) {
                if (level==0 && scene!=0 || scene==3 && (!cached || level!=1)) continue;
                int sign=(dir&1)==0 ? 1 : -1, axis=dir<2 ? 0 : 8;
                var a = new HorizonTile(-4-(axis==0 ? sign : 0), -4-(axis==8 ? sign : 0));
                var b = new HorizonTile(-4,-4);
                for (int v=0; v<16; ++v) for (int u=0; u<16; ++u) {
                    boolean border=(axis==0 ? u : v)==(sign==1 ? 0 : 15);
                    if (scene==0) {
                        a.put(u,v,84,BROWN,0,HorizonTile.EMPTY,0);
                        a.wall(u,v,false,0x777777,0x999999);
                        b.put(u,v,60,BROWN,0,HorizonTile.EMPTY,0);
                    } else if (scene==1) {
                        boolean deck=((axis==0 ? v : u)&3)<2;
                        a.overhang(u,v,63,WATER,78,deck ? 83 : HorizonTile.EMPTY,BROWN);
                        b.overhang(u,v,63,WATER,78,border && deck ? 83 : HorizonTile.EMPTY,BROWN);
                    } else if (scene==2) {
                        a.put(u,v,63,WATER,77,84,BROWN);
                        b.put(u,v,63,WATER,77,border ? 84 : HorizonTile.EMPTY,BROWN);
                    } else {
                        a.overhang(u,v,63,WATER,77,84,BROWN);
                        b.overhang(u,v,border ? 63 : 70,border ? WATER : BROWN,
                                border ? 77 : 74,border ? 84 : 81,BROWN);
                    }
                }
                var grid=new TestGrid();
                grid.add(a,-1);
                grid.add(b,level);
                grid.neighbour=cached ? b : null;
                a.write(detail,(x,z) -> grid.clippedBy(a.x,a.z,x,z));
                DistantMesh.write(outer,grid,-4,-4);
                float[] areas=new float[4];
                int plane=sign==1 ? 0 : 16;
                edgeArea(detail,axis,16-plane,areas);
                edgeArea(outer,axis,plane,areas);
                // The mixed soil and roof have 146 square blocks facing
                // the fine tile and 32 facing back across the seam.
                int expected=switch (scene) {case 0 -> 384; case 1 -> 40; case 2 -> 112; default -> 178;};
                check(areas[0]==expected && areas[1]==sign*(scene==3 ? -114 : expected),
                        "mixed seam "+dir+" "+level+" "+cached+" "+scene+" area "+areas[0]);
                if (scene==0) check(areas[2]==352 && areas[3]==32,"cliff used top color");
            }
    }


    private static void stationaryRange() {
        class Range implements DistantGrid.Near {
            int distance = 8;
            public long coverageKey() { return distance; }
            public boolean covered(int x, int z) { return x*x+z*z <= distance*distance; }
            public HorizonTile fine(int x, int z) { return null; }
        }
        var near = new Range();
        var out = new TestGrid();
        var grid = new DistantGrid(near,out);
        for (int x : new int[]{-10,-11}) grid.put(reduced(flat(x,0,75,BROWN),false));
        grid.sync(0,0,64,1);
        check(grid.tiles()==2,"initial range");
        // No proxy upload, camera motion or tile edit accompanies the change.
        near.distance = 10;
        grid.sync(0,0,64,1);
        check(!grid.resident(-10,0) && grid.resident(-11,0),"stale range overlap");
        near.distance = 12;
        grid.sync(0,0,64,1);
        check(grid.tiles()==0,"range did not hide both columns");
        near.distance = 8;
        grid.sync(0,0,64,1);
        check(grid.tiles()==2 && !grid.sync(0,0,64,1),"stale range gap or redundant work");
        grid.clear(true);
    }

    static void coverage() {
        stationaryRange();
        TestGrid g = new TestGrid();
        DistantGrid d = new DistantGrid(g,g);
        d.put(reduced(flat(11,7,63,WATER),true));
        d.put(reduced(flat(11,7,75,BROWN),false));
        d.put(reduced(flat(11,7,63,WATER),true));
        check(d.tile(11,7).height(0,0,0) == 75,"stale save overtook live data");
        d.put(reduced(flat(12,7,63,WATER),true));
        d.sync(0,0,64,1);
        check(d.count()==1 && d.pending()==1,"upload budget");
        d.sync(0,0,64,1);
        check(!d.sync(0,0,64,1) && d.tiles()==2 && d.pending()==0,"stationary work");
        g.add(flat(11,7,73,BROWN),-1);
        d.invalidate(11,7);
        d.sync(0,0,64,0);
        check(!d.resident(11,7),"proxy over new detail");
        d.sync(0,0,64,4);
        var photo=new TestGrid();
        photo.add(flat(12,7,63,WATER),-1);
        d.capture(photo,photo);
        check(photo.top==256 && photo.water==0 && d.resident(12,7),"independent photo");
        d.discardArchive();
        d.sync(0,0,64,5);
        check(d.count()==0 && g.resident.isEmpty(),"archive disabled");
        g.fine.clear();
        d.invalidate(11,7);
        d.sync(0,0,64,5);
        check(d.tiles()==1 && d.resident(11,7),"lost live data");
        d.put(reduced(flat(11-256,7,35,BROWN),false));
        d.sync(-256,0,64,4);
        check(!d.resident(11,7) && d.resident(11-256,7) && d.count()==1,"toroidal alias");
        d.sync(1874999,-1875000,64,3);
        check(d.count()==0 && d.faces()==0 && d.tiles()==0,"teleport");
        d.clear(true);
    }

    static void filtering() {
        var t = flat(0,0,63,WATER);
        t.put(0,0,100,0xffffff,0,HorizonTile.EMPTY,0);
        var a = reduced(t,true);
        for (int i=0;i<4;i++) {
            check(a.height(i,0,0)==62.875,"raised lake");
            check(a.color(i,0,0)==WATER,"dry bank tinted water at level "+i);
        }
        t=flat(0,0,44,0);
        t.put(0,0,44,0xffffff,0,HorizonTile.EMPTY,0);
        check(reduced(t,false).color(0,0,0)==0x898989,"linear mean");
        var random=new Random(371);
        var g=new TestGrid();
        for (int z=0;z<4;z++) for(int x=0;x<4;x++) {
            t=flat(x,z,54,BROWN);
            for (int i=0;i<256;i++)
                t.put(i&15,i>>4,random.nextInt(-63,321),random.nextInt(1<<24),0,HorizonTile.EMPTY,0);
            g.add(t,0);
        }
        ByteBuffer out=DistantMesh.staging();
        g.put(0,0,out,DistantMesh.write(out,g,0,0));
        check(g.top==4096,"area");
    }

    private static HorizonTile deck(int x,int z,int base,int top) {
        HorizonTile tile = new HorizonTile(x,z);
        for (int u=0; u<16; u++) for (int v=0; v<16; v++)
            tile.overhang(u,v,63,WATER,base,top,0xbb6644);
        return tile;
    }

    // Signed and absolute areas on a shared x plane only. The river
    // and both undersides must survive, with no buried or duplicate faces.
    private static void spans() {
        ByteBuffer out=DistantMesh.staging();
        for (int l=0; l<4; l++) for (int r=0; r<4; r++) {
            var g=new TestGrid();
            g.add(deck(0,0,70,78),l);
            g.add(deck(1,0,74,81),r);
            int n=DistantMesh.write(out,g,0,0);
            float up=0,down=0,sides=0,normal=0,water=0;
            for (int i=0; i<100*n; i+=100) {
                float x=out.getFloat(i),y=out.getFloat(i+4),z=out.getFloat(i+8);
                float ux=out.getFloat(i+24)-x,uy=out.getFloat(i+28)-y,uz=out.getFloat(i+32)-z;
                float vx=out.getFloat(i+72)-x,vy=out.getFloat(i+76)-y,vz=out.getFloat(i+80)-z;
                float nx=uy*vz-uz*vy,ny=uz*vx-ux*vz,nz=ux*vy-uy*vx;
                check(Math.abs(nx)+Math.abs(ny)+Math.abs(nz)>0,"zero area");
                if(out.getInt(i+96)==264) {
                    check(ny>0 && y==62.875f,"water leaked into deck or walls");
                    water+=ny;
                } else if(ny>0) up+=ny;
                else if(ny<0) down-=ny;
                else if(x==16 && nx!=0) { sides+=Math.abs(nx); normal+=nx; }
                if(ny==0) check(y>=70,"solid curtain under bridge");
            }
            check(up==512 && down==512 && water==512,"roof or ground lost");
            check(sides==112 && normal==16,"buried wall or missing mixed seam");
        }
        var t=deck(-8,-2,200,202);
        for (int i=0; i<256; i+=2) t.overhang(i&15,i>>4,63,WATER,170,172,0x999999);
        var mixed=reduced(t,false);
        check(!mixed.same(reduced(deck(-8,-2,200,202),false)),"ignored volume update");
        for (int l=0;l<4;l++) {
            int k=DistantTile.index(l,9,8);
            check(DistantTile.top(mixed.span(k,0))==172 && DistantTile.base(mixed.span(k,1))==200,
                  "separate layers fused");
        }
        t=flat(0,0,63,WATER);
        t.overhang(0,0,63,WATER,112,116,0x555555);
        var needle=reduced(t,false);
        check(needle.span(0,0)!=0 && needle.span(DistantTile.index(1,0,0),0)==0,
              "thin features grew with the footprint");
        t=flat(0,0,73,0x226611);
        for(int u=0;u<16;u++) for(int v=0;v<16;v++) t.wall(u,v,false,0x442211,0x998877);
        var cliff=reduced(t,false);
        for(int l=0;l<4;l++)
            check(cliff.wall(DistantTile.index(l,8,7))==0x998877 && cliff.color(l,8,7)==0x226611,"grass cliff");
    }

    static void shore() {
        // Half the 2x2 children are all water. The other half have a
        // 50:50 split. The original footprint is 75% water, whereas a
        // second majority vote would turn the entire lake into land.
        var t=flat(-151,36,63,WATER);
        for(int v=0;v<16;v++) for(int u=0;u<16;u++) if((u&3)==3) {
            t.put(u,v,107,BROWN,0,HorizonTile.EMPTY,0);
            t.wall(u,v,false,0x775533,0x514133);
        }
        var lake=reduced(t,false);
        for(int l=0;l<4;l++) for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
            boolean dry=l==0 && (x&2)!=0;
            int i=DistantTile.index(l,x,z);
            check(lake.height(i)==(dry?107:62.875f),"shore height or vote");
            check(lake.color(l,x,z)==(dry?BROWN:WATER),"mixed top colors");
            check(lake.wall(i)==(dry?0x514133:WATER),"mixed wall colors");
        }
        // Repeated reductions must not leak the last tile's color,
        // height or sample count. Compare to a direct area calculation.
        var r=new Random(1986);
        for(int rep=0;rep<40;rep++) {
            int[] h=new int[256];
            int[] colors=new int[256];
            for(int i=0;i<h.length;i++) {
                colors[i]=(r.nextBoolean()?HorizonTile.WATER:0)|r.nextInt(1<<24);
                h[i]=r.nextInt(5)==0?HorizonTile.EMPTY:r.nextInt(-62,286);
            }
            var source=new DistantTile.Surface() {
                public int height(int x,int z) { return h[x+16*z]; }
                public int color(int x,int z) { return colors[x+16*z]; }
            };
            var tile=new DistantTile(rep,-rep,true,source);
            for(int level=0;level<4;level++) {
                int step=2<<level;
                for(int v=0;v<16;v+=step) for(int u=0;u<16;u+=step) {
                    int[] counts=new int[2],elevation=new int[2];
                    double[][] rgb=new double[2][3];
                    for(int z=v;z<v+step;z++) for(int x=u;x<u+step;x++) {
                        int i=x+z*16;
                        if(h[i]==HorizonTile.EMPTY) continue;
                        int wet=(colors[i]&HorizonTile.WATER)==0?0:1;
                        counts[wet]++;
                        elevation[wet]+=h[i];
                        for(int c=0;c<3;c++) rgb[wet][c]+=TerrainColor.linear(colors[i]>>(8*c));
                    }
                    int k=counts[1]>counts[0]?1:0,n=counts[k];
                    float y=n==0?HorizonTile.EMPTY:Math.round((double)elevation[k]/n)-k*.125f;
                    check(tile.height(level,u,v)==y,"multilevel mean height");
                    if(n==0) continue;
                    int value=tile.color(level,u,v);
                    check((value&HorizonTile.WATER)==k*HorizonTile.WATER,"liquid mask");
                    for(int c=0;c<3;c++)
                        check(Math.abs((value>>(c*8)&255)-TerrainColor.encode(rgb[k][c]/n))<=1,"area color");
                }
            }
        }
    }

    static void handoffs() {
        var near = new TestGrid();
        var grid = new DistantGrid(near,near);
        // Two patches straddle the view circle, one on each side.
        // A step must not punch a hole into either neighbour.
        for (int x : new int[]{-24,-23,-22,-21,20,21,22,23})
            grid.put(reduced(flat(x,0,63,WATER),true));
        grid.sync(0,0,23,8);
        check(grid.tiles() == 8,"partial live edge");
        var photo = new TestGrid();
        grid.capture(photo,photo);
        check(photo.top == 7*256,"capture exceeded strict radius");
        grid.sync(1,0,23,0);
        check(grid.resident(-22,0) && grid.resident(22,0),"sibling vanished at edge");

        // At a near handoff spend at most one extra batch. No proxy
        // overlaps detail. A photograph must not consume a live change.
        for (int x : new int[]{-22,22}) {
            near.add(flat(x,0,65,BROWN),-1);
            grid.invalidate(x,0);
        }
        int before = near.calls;
        grid.sync(1,0,23,1);
        check(near.calls-before == 2,"handoff reuploaded or removed a whole group");
        check(!grid.resident(-22,0) && !grid.resident(22,0)
                && grid.resident(-21,0) && grid.resident(21,0),"detail overlap or missing sibling");
        near.fine.clear();
        grid.invalidate(-22,0);
        grid.invalidate(22,0);
        var empty = new TestGrid();
        grid.capture(empty,empty);
        grid.sync(1,0,23,1);
        check(grid.resident(-22,0) && grid.resident(22,0),"released detail waited for refinement");
        grid.sync(1,0,23,8);
        check(!grid.sync(1,0,23,8),"stale handoff");
        grid.clear(true);
    }

    // Inspect actual packed faces at one boundary after each frame. The
    // taller group owns the east-facing wall. Its lower end must meet the
    // other group's installed top even while a different LOD is pending.
    private static final class InstalledEdge implements DistantGrid.Upload {
        final int border;
        int uploads;
        float top = Float.NaN, lo = Float.NaN, hi = Float.NaN;
        InstalledEdge(int border) { this.border = border; }
        public void put(int x, int z, ByteBuffer data, int count) {
            if (count != 0) uploads++;
            if (z != 0 || (x != border && x != border-4)) return;
            if (x == border) top = Float.NaN;
            else lo = hi = Float.NaN;
            for (int i=0; i<count*16; i+=16) {
                int geometry = data.getInt(i);
                int dir = geometry >>> 24, corner = geometry & 65535;
                if (x == border && dir == 4 && corner == 0) top = data.getFloat(i+4);
                if (x != border && dir == 1 && corner == 64) {
                    lo = data.getFloat(i+4);
                    hi = data.getFloat(i+8);
                }
            }
        }
        void joined() {
            check(hi == 96 && lo == top,"wall " + lo + ".." + hi + " meets installed top " + top);
        }
    }

    private static void movingEdges() {
        int x = -64;
        var edge = new InstalledEdge(x);
        var near = new TestGrid();
        var grid = new DistantGrid(near,edge,true);
        grid.put(reduced(flat(x-1,0,96,BROWN),false));
        var slope = flat(x,0,56,BROWN);
        for (int z=0; z<16; z++) for (int u=0; u<4; u++)
            slope.put(u,z,80,BROWN,0,HorizonTile.EMPTY,0);
        grid.put(reduced(slope,false));
        grid.sync(x-33,0,64,8);
        edge.joined();
        check(edge.top == 68,"expected eight-block average");
        for (int dir : new int[]{1,-1}) {
            // Seven higher-priority additions leave one slot for a
            // two-group transition. A second batch can finish the pair.
            for (int i=-3; i<=3; i++)
                grid.put(reduced(flat(x-32+i*4,8*dir,75,BROWN),true));
            int center = dir==1 ? x-32 : x-33;
            edge.uploads=0;
            grid.sync(center,0,64,8);
            check(edge.uploads<=8,"borrowed the near reserve for refinement");
            edge.joined();
            float[] captured = {Float.NaN};
            grid.capture(near,(gx,gz,data,count) -> {
                if (gx == x && gz == 0) captured[0] = data.getFloat(4);
            });
            check(captured[0] == (dir==1 ? 80 : 68),"capture inherited a pending live LOD");
            edge.uploads=0;
            grid.sync(center,0,64,8);
            check(edge.uploads<=8 && grid.pending()==0,"stalled transition");
            edge.joined();
            check(edge.top==(dir==1 ? 80 : 68),"wrong final LOD");
        }
        grid.clear(true);

        // A known outer neighbour first enters the radius with a
        // one-upload budget. A photograph still clips to the strict disk.
        grid.put(reduced(flat(x-1,0,96,BROWN),false));
        grid.sync(x-65,0,64,8);
        check(Float.isNaN(edge.lo),"invented a wall against an unknown neighbour");
        grid.put(reduced(flat(x,0,65,BROWN),true));
        grid.sync(x-65,0,64,8);
        check(grid.tiles()==1 && !grid.resident(x,0),"expanded live radius");
        var photo = new TestGrid();
        grid.capture(photo,photo);
        check(photo.top==256 && photo.wall==0,"outside sample entered capture");
        edge.uploads=0;
        grid.sync(x-64,0,64,1);
        check(edge.uploads==1 && grid.tiles()==2,"outer handoff budget");
        edge.joined();
        grid.discardArchive();
        grid.sync(x-64,0,64,8);
        check(grid.tiles()==1 && Float.isNaN(edge.lo),"stale wall after archive removal");
        grid.clear(true);
    }

    public static void main(String[] args) {
        filtering(); seams(); cachedEdges(); coverage(); spans(); shore();
        handoffs(); movingEdges();
        System.out.println("PASS mixed soil and deck seams, undersides, shore filtering, moving handoffs, eviction, photo and teleport");
    }
}
