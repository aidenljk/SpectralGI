import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;

/** Actual generated QA coast. Check the entire capture and then independently
 * intersect one ray per top face with the exported OptiX geometry. */
public final class LandscapeCaptureTest {
    record Column(int x,int z) {}
    record Cell(int x,int z,int width) {}
    record Face(float height,boolean up,boolean water) {}
    record Target(float x,float height,float z,float start) {}
    static void check(boolean good,String why) { if(!good) throw new AssertionError(why); }

    static void inspect(String file) throws Exception {
        var s=SceneSnapshot.load(Path.of(file));
        var exact=new HashSet<Column>();
        var patches=new HashSet<Column>();
        var coarse=new HashMap<Column,BitSet>();
        var targets=new ArrayList<Target>();
        int water=0,faces=0;
        int[] levels=new int[5];
        for(var section:s.sections) {
            int sx=section.x(),sz=section.z();
            if(section.y()!=SceneSnapshot.LANDSCAPE_KEY_Y) {
                if(section.count()>0 && section.y()<4096) exact.add(new Column(sx,sz));
                continue;
            }
            check((sx&3)==0 && (sz&3)==0 && patches.add(new Column(sx,sz)),"unaligned or duplicate");
            var data=section.quads().duplicate().order(ByteOrder.nativeOrder());
            var columns=new HashMap<Cell,ArrayList<Face>>();
            for(int i=0;i<section.count();++i) {
                int at=i*100,m=data.getInt(at+96);
                check(m==8 || m==264,"material");
                for(int j=0;j<4;++j) {
                    int p=at+24*j;
                    float x=data.getFloat(p),y=data.getFloat(p+4),z=data.getFloat(p+8);
                    check(x>=0 && x<=64 && z>=0 && z<=64 && y>=-64 && y<=320,"position");
                }
                faces++;
                float h=data.getFloat(at+4);
                if(h!=data.getFloat(at+52)) continue;
                int x=(int)data.getFloat(at),z=(int)data.getFloat(at+8);
                int w=(int)data.getFloat(at+48)-x,d=(int)data.getFloat(at+56)-z;
                check(d==w && w>=2 && w<=16 && (w&(w-1))==0 && x%w==0 && z%w==0,"bad level");
                boolean up=data.getFloat(at+32)==z+w;
                check(data.getFloat(at)==x && data.getFloat(at+8)==z
                        && data.getFloat(at+48)==x+w && data.getFloat(at+56)==z+w
                        && data.getFloat(at+28)==h && data.getFloat(at+76)==h
                        && data.getFloat(at+24)==x+(up?0:w) && data.getFloat(at+32)==z+(up?w:0)
                        && data.getFloat(at+72)==x+(up?w:0) && data.getFloat(at+80)==z+(up?0:w),
                        "invalid horizontal face");
                var stack=columns.computeIfAbsent(new Cell(x,z,w),k->new ArrayList<>(5));
                stack.add(new Face(h,up,m==264));
                check(stack.size()<=5,"too many roofs");
                if(stack.size()>1) continue;
                // Only distinct horizontal footprints must be disjoint.
                // Each can carry soil plus two detached solid spans.
                levels[Integer.numberOfTrailingZeros(w)]++;
                var key=new Column(sx+(x>>4),sz+(z>>4));
                var bits=coarse.computeIfAbsent(key,k->new BitSet(256));
                for(int v=z;v<z+d;v++)for(int u=x;u<x+w;u++) {
                    int cell=(v&15)*16+(u&15);
                    check(!bits.get(cell),"overlapping footprints");
                    bits.set(cell);
                }
            }
            for(var entry:columns.entrySet()) {
                var cell=entry.getKey();
                var stack=entry.getValue();
                stack.sort(java.util.Comparator.comparingDouble(Face::height));
                check((stack.size()&1)!=0,"unpaired roof");
                for(int i=0;i<stack.size();i++) {
                    var f=stack.get(i);
                    check(f.up==((i&1)==0) && (i==0 || f.height>stack.get(i-1).height),
                            "missing or overlapping soil, underside or roof");
                    if(f.water) {
                        ++water;
                        check(i==0 && f.height-Math.floor(f.height)==.875,"waterline");
                    }
                    if(!f.up) continue;
                    // A ray from above the upper deck cannot test the river.
                    // Start in the air gap above each covered top instead.
                    float start=i+1==stack.size()?350:(f.height+stack.get(i+1).height)*.5f;
                    targets.add(new Target((float)(sx*16+cell.x+.467*cell.width-s.originX),f.height,
                            (float)(sz*16+cell.z+.531*cell.width-s.originZ),start));
                }
            }
        }
        for(var pair:coarse.entrySet()) {
            check(!exact.contains(pair.getKey()),"overlap with exact column");
            check(pair.getValue().cardinality()==256,"hole in existing column");
        }
        check(coarse.size()>1000 && levels[1]>0 && levels[2]>0 && levels[3]>0 && water>0,"capture with stored terrain required");
        System.out.printf("%s %d groups, %d tiles %d faces %d water %s%n",
                file,patches.size(),coarse.size(),faces,water,java.util.Arrays.toString(levels));
        if(!Boolean.getBoolean("trace")) return;
        try(var scene=RayScene.open(s)) {
            var list=new RayBatch(16384);
            var down=new RayBatch.Vec3(0,-1,0);
            for(int base=0;base<targets.size();base+=list.capacity()) {
                list.clear();
                for(int i=base;i<targets.size() && i<base+list.capacity();i++) {
                    var t=targets.get(i);
                    list.intersect(new RayBatch.Vec3(t.x,t.start,t.z),down,550,480,RayBatch.LOOK);
                }
                scene.trace(list);
                for(int i=0;i<list.size();i++) {
                    var r=list.get(i);
                    var t=targets.get(base+i);
                    check(r.event()==RayBatch.Event.SURFACE && r.kind()==8 && Math.abs(r.distance()+t.height-t.start)<.002,
                            "incorrect native world-space height "+t+" "+r.event()+" "+r.distance()+" "+r.kind());
                }
            }
            System.out.printf("%d ray queries matched top faces%n",targets.size());
        }
    }
    public static void main(String[] args) throws Exception {
        check(args.length>0,"Pass a QA landscape capture");
        try { for(String path:args) inspect(path); }
        finally { if(Boolean.getBoolean("trace")) NativeBridge.offlineClose(); }
        System.out.println("PASS bounded disjoint terrain");
    }
}
