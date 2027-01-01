import dev.spectralgi.api.MaterialGraph;
import java.nio.*;
import java.util.*;
import java.util.zip.CRC32C;
import static dev.spectralgi.api.MaterialGraph.Input.*;

/** Run in a fresh JVM for each arm of the A/B/B/A test in docs/testing.md.
 * Keep graph construction, packing and CRC outside the measured interval. */
public final class MaterialTime {
    static final String[] CASES={"celadon","axes1","axes12","axes24","mix12","mix24","authoredSpec","authoredNormal"};
    static IntBuffer plane(int n) {
        return ByteBuffer.allocateDirect(n*n*4).order(ByteOrder.nativeOrder()).asIntBuffer();
    }
    static long crc(IntBuffer a) {
        var c=new CRC32C();
        for (int i=0;i<a.capacity();i++) {
            int v=a.get(i);
            for(int j=0;j<32;j+=8)c.update(v>>>j);
        }
        return c.getValue();
    }
    static MaterialGraph.Instance stripes(int size,boolean mixed) {
        var g=new MaterialGraph.Builder();
        var u=g.input(U);
        var v=g.input(V);
        var seed=g.parameter("phase",.3f,0,1);
        for (int i=1;i<=size;i++) {
            u=u.add(seed).multiply(1.13f+i*.12f).sin();
            v=v.add(seed).multiply(.88f+i*.12f).sin();
        }
        if(mixed) {
            var t=u.multiply(.5f).add(.5f);
            u=v.mix(u,g.input(RED));
            v=t.mix(v,g.input(BLUE));
        }
        return g.output(MaterialGraph.Output.ROUGHNESS,u.multiply(.48f).add(.5f))
                .output(MaterialGraph.Output.OCCLUSION,v.multiply(.25f).add(.7f))
                .compile().instance().with("phase",.21f);
    }
    public static void main(String[] args) {
        int w=1024;
        var a=plane(w);var s=plane(w);var n=plane(w);
        var r=new Random(41812);
        for(int i=0;i<w*w;i++) {
            a.put(i,0xff000000|r.nextInt());n.put(i,r.nextInt());s.put(i,r.nextInt());
        }
        var art=new example.Celadon().materialGraph("minecraft:block/cyan_terracotta").orElseThrow();
        int id=0;
        System.out.println("case,nodes,second_ms,median_ms,eighth_ms,spec_crc32c,normal_crc32c");
        for(var graph : new MaterialGraph.Instance[]{art, stripes(1,false),stripes(12,false),stripes(24,false),
                stripes(12,true),stripes(24,true),art,art}) {
            boolean hasS=id==6,hasN=id==7;
            long[] times=new long[9];
            for(int repeat=-6;repeat<times.length;repeat++) {
                long t=System.nanoTime();
                graph.bake(w,w,0,w,hasS,hasN,a,s,n);
                if (repeat>=0)times[repeat]=System.nanoTime()-t;
            }
            Arrays.sort(times);
            System.out.printf(Locale.ROOT,"%s,%d,%.3f,%.3f,%.3f,%08x,%08x%n",CASES[id++],graph.parent().nodeCount(),
                    times[1]*1e-6,times[4]*1e-6,times[7]*1e-6,crc(s),crc(n));
        }
    }
}