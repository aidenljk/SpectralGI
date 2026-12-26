import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.Locale;

/** Surfaces between stacked panes must disappear and reappear with the neighbour.
 * Check primitive ids and compare transmission to an unsplit slab on both backends. */
public final class PaneSeamTest {
    static final int TINT = 0x88888802, LAMP = 5 | (1<<18) | (128<<19);
    static final int W=24, H=16, SAMPLES=128;
    static final Vec3 UP=new Vec3(0,1,0), DOWN=new Vec3(0,-1,0);
    static ByteBuffer memory(int bytes) { return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()); }

    static void cap(ByteBuffer b, int x, int y, int z, int material, boolean up) {
        for(int k=0;k<4;k++) {
            int i=up?k:3-k;
            b.putFloat(x+(i<2?0:1)).putFloat(y).putFloat(z+(i==0||i==3?0:1))
             .putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        b.putInt(material);
    }

    static SceneSnapshot.Section section(int y, ByteBuffer q) {
        return new SceneSnapshot.Section(0,y,0,q.position()/100,q.flip());
    }

    static float[] camera(boolean wet) {
        float[] c=new float[32];
        c[0]=c[2]=.5f; c[1]=14.8f; c[4]=c[6]=c[11]=1;
        c[12]=.01f; c[13]=(float)W/H; c[15]=-1; c[18]=wet?1:-1; c[23]=64; c[27]=1;
        if(wet) c=Environment.from(c).waves(true,1).waterGeometry(2).snapshot();
        return GraphicsProgram.compile("spectralgi 1\nsky=0\nkey=0\n").apply(c);
    }

    static void probe(int a,int b,boolean split,boolean reverse) {
        var scene=new SceneSnapshot();
        scene.camera=camera(false);
        scene.atlasW=scene.atlasH=1;
        scene.atlas=memory(4).putInt(0,-1);
        int base=split?15:14;
        var q=memory(400);
        cap(q,0,base,0,a,false);
        cap(q,0,base+1,0,a,true);
        if(split) {
            scene.sections.add(section(0,q));
            q=memory(200);
        }
        cap(q,0,split?0:15,0,b,false);
        cap(q,0,split?1:16,0,b,true);
        scene.sections.add(section(split?1:0,q));
        if(reverse) Collections.reverse(scene.sections);
        try(var r=RayScene.open(scene)) {
            var rays=new RayBatch(2);
            rays.step(new Vec3(.43f,base+.5f,.46f),UP,550,42,a,0,RayBatch.TRANSMIT);
            rays.step(new Vec3(.53f,base+1.5f,.46f),DOWN,550,42,b,0,RayBatch.TRANSMIT);
            r.trace(rays);
            for(int i=0;i<2;i++) {
                var hit=rays.get(i);
                if(hit.event()!=RayBatch.Event.BOUNDARY || hit.distance()!=(a==b?1.5f:.5f))
                    throw new AssertionError("wrong interface "+hit.distance()+" split="+split+" reverse="+reverse);
                if(a==b && (hit.medium()!=0 || hit.quad()!=(i==1?0:split?1:3)))
                    throw new AssertionError("exterior cap or medium lost");
            }
        }
    }

    static void incident(boolean rough,boolean contact) {
        var s=new SceneSnapshot();
        s.camera=camera(false);
        if(rough) s.camera=GraphicsProgram.compile("spectralgi 1\nfrost=.28\n").apply(s.camera);
        s.atlasW=s.atlasH=1;
        s.atlas=memory(4).putInt(0,-1);
        var q=memory(100);
        // Either the exit of the tint, or the flipped entry of the adjacent ice.
        cap(q,0,1,0,contact?6:TINT,!contact);
        if(contact) for(int i=0;i<4;i++) q.putInt(24*i+20,(TINT>>>(8*i))<<24 | 0xffffff);
        s.sections.add(section(0,q));
        try(var scene=RayScene.open(s)) {
            int n=rough?128:3;
            var rays=new RayBatch(2*n);
            for(int i=0;i<n;i++) {
                Vec3 dir=i==0?new Vec3(.85f,.4f,0):UP;
                int branch=rough || i==0?0:i==1?RayBatch.REFLECT:RayBatch.TRANSMIT;
                Vec3 start=new Vec3(.12f,.72f,.48f);
                for(int medium:new int[]{0,TINT}) rays.step(start,dir,550,1103+i,medium,0,branch);
            }
            scene.trace(rays);
            int reflected=0,transmitted=0;
            for(int i=0;i<n;i++) {
                var a=rays.get(2*i);
                var b=rays.get(2*i+1);
                if(a.event()!=RayBatch.Event.BOUNDARY || a.roughBoundary()!=rough ||
                   a.reflected()!=b.reflected() || a.medium()!=b.medium() || a.outer()!=0 ||
                   !(a.segment()<1 && a.segment()>0) || a.segment()!=b.segment() ||
                   a.weight()!=b.weight() || !a.direction().equals(b.direction()))
                    throw new AssertionError("incident mismatch rough="+rough+" contact="+contact+
                            " reflected="+a.reflected()+" medium="+a.medium()+" segment="+a.segment()+" vs "+b.segment());
                if(!(a.weight()>0)) continue;
                if(a.reflected()) {
                    if(a.medium()!=TINT) throw new AssertionError("lost tint on reflection");
                    reflected++;
                } else {
                    if(a.medium()!=(contact?6:0)) throw new AssertionError("failed transmission");
                    transmitted++;
                }
            }
            if(reflected==0 || transmitted==0) throw new AssertionError("both lobes required");
        }
    }

    static void upload(int sy,ByteBuffer b) {
        NativeBridge.offlineSection(0,sy,0,b.flip(),b.remaining()/100);
    }

    static void lower(int top,boolean wet) {
        var q=memory(13500);
        cap(q,0,15,0,TINT,false);
        cap(q,0,top,0,TINT,true);
        cap(q,0,18,0,LAMP,false);
        // Request the deferred GAS path. With displacement active this
        // section also needs a second GAS omitting the original water.
        for(int i=0;i<128;i++) cap(q,8+i%8,10,i/8,0,true);
        if(wet) cap(q,4,13,4,3,true);
        upload(0,q);
    }

    static void upper() {
        var q=memory(200);
        cap(q,0,0,0,TINT,false);
        cap(q,0,1,0,TINT,true);
        upload(1,q);
    }

    static double measure(boolean cpu,boolean wet) throws Exception {
        float[] settings={0,3,1,1,0,8,0,0,0,0,0,64,8,0,0,.5f,0,1023,0,.05f,.75f,.3f,0};
        NativeBridge.offlineBegin(W,H,settings,camera(wet),null,true);
        var film=memory(W*H*16);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,SAMPLES);
            NativeBridge.offlineCpuStart(4);
            try {
                long end=System.nanoTime()+30_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<SAMPLES && System.nanoTime()<end) Thread.sleep(5);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            NativeBridge.offlineRender(SAMPLES,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        double sum=0;
        for(int p=0;p<film.capacity();p+=16) {
            if(film.getFloat(p+12)!=SAMPLES) throw new AssertionError("incomplete film");
            sum+=.2126*film.getFloat(p)+.7152*film.getFloat(p+4)+.0722*film.getFloat(p+8);
        }
        if(!(sum>0 && Double.isFinite(sum))) throw new AssertionError("empty film");
        return sum/(W*H*SAMPLES);
    }

    static void edit(boolean cpu,boolean wet) throws Exception {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,memory(4).putInt(0,-1));
        lower(16,wet);
        double single=measure(cpu,wet);
        upper();
        double pair=measure(cpu,wet);
        NativeBridge.offlineSection(0,1,0,null,0);
        double restored=measure(cpu,wet);
        upper();
        double reloaded=measure(cpu,wet);
        NativeBridge.offlineSection(0,1,0,null,0);
        lower(17,wet);
        double slab=measure(cpu,wet);
        System.out.printf(Locale.ROOT,"%s wet=%s single %.6f pair %.6f restored %.6f reloaded %.6f slab %.6f%n",
                          cpu?"Embree":"OptiX",wet,single,pair,restored,reloaded,slab);
        if(Math.abs(single/restored-1)>1e-5 || Math.abs(pair/slab-1)>1e-5 || Math.abs(reloaded/slab-1)>1e-5)
            throw new AssertionError("stale or unmerged seam");
        // At near-normal incidence the second metre multiplies Beer transmission.
        if(Math.abs(pair/single-(.15+.845*136/255))>.02) throw new AssertionError("absorption");
    }

    public static void main(String[] args) throws Exception {
        for(boolean rough:new boolean[]{false,true}) for(boolean contact:new boolean[]{false,true})
            incident(rough,contact);
        probe(TINT,TINT,false,false);
        probe(6,6,true,false);
        probe(1,1,true,true);
        probe(TINT,TINT,true,true);
        probe(TINT,0x66666602,true,false);
        probe(TINT,1,false,false);
        for(boolean cpu:new boolean[]{false,true}) for(boolean wet:new boolean[]{false,true}) edit(cpu,wet);
        System.out.println("PASS");
    }
}
