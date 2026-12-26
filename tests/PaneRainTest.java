import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.PrecipitationField;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Result;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import static dev.spectralgi.api.RayBatch.*;

/** A vertical centre pane with an indoor face, an exposed half and an overhang. */
public final class PaneRainTest {
    static final int N=8192;
    static final Vec3 LEFT=new Vec3(-1,0,0),RIGHT=new Vec3(1,0,0);
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String what) { if(!ok) throw new AssertionError(what); }
    static void vertical(ByteBuffer q,float x,float y,float z,float radius,int m,boolean positive,int contact) {
        for(int k=0;k<4;k++) {
            int i=positive?k:3-k;
            int a=contact==0?255:(contact>>>(8*k))&255;
            q.putFloat(x).putFloat(y+(i==0||i==3?-radius:radius)).putFloat(z+(i<2?-radius:radius))
                    .putFloat(.5f).putFloat(.5f).putInt((a<<24)|0xffffff);
        }
        q.putInt(m);
    }
    static void roof(ByteBuffer q,float start,float end,float z) {
        for(int i=0;i<4;i++) q.putFloat(i<2?start:end).putFloat(4).putFloat(i==0||i==3?z:4)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(0);
    }
    static SceneSnapshot window(int material,int contact,float rain,float time,float wind,boolean enabled) {
        var scene=new SceneSnapshot();
        float[] c=scene.camera;
        c[0]=3.5f; c[1]=1.5f; c[2]=1.5f; c[3]=-1; c[8]=-1; c[10]=1;
        c[12]=.023f; c[13]=1; c[15]=1; c[18]=time; c[23]=64; c[27]=1;
        scene.camera=Environment.from(c).wetSurfaces(enabled).weather(rain,1,0,1).wind(wind,8).snapshot();
        scene.atlasW=scene.atlasH=scene.atlasUvRows=1;
        scene.atlas=memory(4).putInt(0,-1);
        var q=memory(5*100);
        vertical(q,2.5625f,2,2,2,material,true,contact);
        vertical(q,2.4375f,2,2,2,material,false,0);
        roof(q,0,3,0);
        roof(q,3,4,2);
        vertical(q,.5f,1.5f,1.5f,.085f,5|(4<<8),true,0);
        scene.sections.add(new SceneSnapshot.Section(0,0,0,5,q.flip()));
        return scene;
    }
    static SceneSnapshot shower(float time) {
        return window(1,0,1,time,(float)Math.PI,true);
    }
    static Vec3 origin(int i,float x,int offset) {
        return new Vec3(x,1+((i*3457)&8191)/8192f,1+offset+((i*701)&8191)/8192f);
    }
    static int inspect(SceneSnapshot s,boolean detail) {
        int wet=0,reflection=0,deflected=0;
        try(var scene=RayScene.open(s)) {
            var rays=new RayBatch(N*(detail?5:1));
            for(int i=0;i<N;i++) {
                rays.intersect(origin(i,3.5f,0),LEFT,550,0,LOOK);
                if(!detail) continue;
                rays.intersect(origin(i,3.5f,1),LEFT,550,0,LOOK);
                rays.intersect(origin(i,1.5f,0),RIGHT,550,0,LOOK);
                rays.step(origin(i,3.5f,0),LEFT,550,i*747796405+17,0,0,LOOK);
                rays.step(origin(i,2.5f,0),RIGHT,550,i*1013904223+13,1,0,LOOK);
            }
            scene.trace(rays);
            for(int i=0;i<N;i++) {
                int j=detail?5*i:i;
                Result h=rays.get(j);
                check(h.event()==Event.BOUNDARY && h.front(),"pane");
                if(h.wetGlass()) wet++;
                if(!detail) continue;
                check(!rays.get(j+1).wetGlass() && !rays.get(j+2).wetGlass(),"shelter");
                Result front=rays.get(j+3),back=rays.get(j+4);
                check(front.wetGlass()==h.wetGlass() && back.wetGlass()==h.wetGlass(),"two sides");
                if(!h.wetGlass()) {
                    check(front.delta() && back.delta(),"dry area");
                    continue;
                }
                check(h.coat()==255 && h.alpha()==0 && h.shadingNormal().x()>.84f,"cap normal");
                check(front.shadingNormal().dot(back.shadingNormal())<-.9999f,"normal orientation");
                for(int side=0;side<2;side++) {
                    Result step=side==0?front:back;
                    check(!step.delta() && step.facetCount()>0 && step.fresnel()==0 && step.pdf()==0,"sampled");
                    if(step.weight()==0) continue;
                    boolean toAir=(side==0)==step.reflected();
                    check(step.direction().x()*(toAir?1:-1)>0 && step.medium()==(toAir?0:1) && step.outer()==0,"medium");
                    if(step.reflected()) {
                        reflection++;
                        check(step.eta()==1,"reflection eta");
                    } else {
                        check(step.facetCount()>=2 && (step.eta()>1)==toAir,"net eta");
                        if(Math.abs(step.direction().x())<.99995f) deflected++;
                    }
                }
            }
        }
        if(detail) {
            System.out.printf(Locale.ROOT,"%d wet, %d reflected, %d deflected%n",wet,reflection,deflected);
            check(reflection>15 && deflected>wet,"directions");
        }
        return wet;
    }
    static SceneSnapshot phase(float time,byte type) {
        var cell=new byte[PrecipitationField.SIZE];
        java.util.Arrays.fill(cell,type);
        var s=window(1,0,0,time,(float)Math.PI,true);
        s.camera=Environment.from(s.camera).rain(1)
                .precipitationField(new PrecipitationField(-30,-30,-30,4,cell)).snapshot();
        return s;
    }
    static void queries() {
        final float time=21.25f,wind=(float)Math.PI;
        int open=inspect(shower(time),true);
        check(open>N/12 && open<N/3,"exposed fraction");
        check(inspect(phase(time,PrecipitationField.RAIN),false)==open,"rain behind a dry camera");
        check(inspect(phase(time,PrecipitationField.SNOW),false)==0,"regional snow");
        check(inspect(shower(time+64),false)==open,"loop seam");
        int lee=inspect(window(1,0,1,time,0,true),false);
        check(lee>0 && lee<open/3,"wind orientation");
        check(inspect(window(0x5599bb02,0,1,time,wind,true),false)==open,"stained glass");
        check(inspect(window(1,6,1,time,wind,true),false)==0,"solid contact");
        check(inspect(window(1,0,1,time,wind,false),false)==0,"disabled");
        check(inspect(window(1,0,-1,time,wind,true),false)==0,"snow");
        check(inspect(window(1,0,0,time,wind,true),false)==0,"dry");
        var frosted=shower(time);
        frosted.camera=GraphicsProgram.compile("spectralgi 1\nfrost=.2").apply(frosted.camera);
        check(inspect(frosted,false)==0,"do not replace a rough material");
        var packed=shower(time);
        packed.camera=GraphicsProgram.compile("spectralgi 1\nglass_water=value").apply(packed.camera);
        check(inspect(packed,true)==open,"identity pack");
        packed.camera=GraphicsProgram.compile("spectralgi 1\nglass_water=0").apply(packed.camera);
        check(inspect(packed,false)==0,"disabled by pack");
        packed=window(1,0,0,time,wind,false);
        packed.camera=GraphicsProgram.compile("spectralgi 1\nglass_water=vec3(.2,0,source.x*step(.5,normal.x))").apply(packed.camera);
        check(inspect(packed,false)==N,"authored film");
    }

    static double render(SceneSnapshot s,int mode) throws Exception {
        final int side=48,count=side*side,spp=128;
        var film=memory(count*16);
        if(mode==-1 || mode==-3) {
            s.uploadRealtime();
            int flags=1|32|4|(mode==-1?NativeBridge.SPECTRAL_WALK:0);
            for(int i=0;i<spp;++i) NativeBridge.render(0,side,side,s.camera,flags,6,0);
            NativeBridge.readLinear(film);
        } else {
            s.uploadOffline();
            float[] options={0,3,1,1,0,0,1,0,0,1,0,0,1,0,.01f,.5f,0,211,Math.max(0,mode),.04f,.75f,.3f,0};
            NativeBridge.offlineBegin(side,side,options,s.camera,null,true);
            if(mode==-2) {
                NativeBridge.offlineCpuSchedule(0,spp);
                NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+60_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<spp && System.nanoTime()<end) Thread.sleep(10);
                    check(NativeBridge.offlineCpuPasses()>=spp,"CPU timeout");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(film,null,null,null);
            } else {
                int batch=mode==0?8:1;
                for(int i=0;i<spp;i+=batch) NativeBridge.offlineRender(batch,0,0,side,side);
                NativeBridge.offlineRead(film,null,null,null,null);
            }
        }
        double sum=0;
        for(int i=0;i<count;i++) {
            float scale=mode==-1 || mode==-3?1:film.getFloat(16*i+12);
            check(scale>0,"empty frame");
            sum+=film.getFloat(16*i+4)/scale;
        }
        check(sum>0 && Double.isFinite(sum),"invalid energy");
        return sum/count;
    }
    public static void main(String[] args) throws Exception {
        queries();
        NativeBridge.load();
        try {
            var exposed=shower(21.25f);
            var dry=window(1,0,1,21.25f,(float)Math.PI,false);
            double ref=0;
            for(int mode:new int[]{0,-2,-1,-3,2}) {
                double clear=render(dry,mode),wet=render(exposed,mode);
                double ratio=wet/clear;
                System.out.printf(Locale.ROOT,"mode %d dry %.6f rain %.6f relative %.5f%n",mode,clear,wet,ratio);
                check(ratio>.58 && ratio<.985,"finite lamp through wet glass");
                if(mode==0 || mode==-2) {
                    // Keep sky, cloud cover and camera-local rain fixed. Changing
                    // the rain gradient here also changes the incident light.
                    var mapped=phase(21.25f,PrecipitationField.RAIN);
                    var env=Environment.from(mapped.camera).weather(1,1,0,1);
                    mapped.camera=env.snapshot();
                    double regional=render(mapped,mode);
                    mapped.camera=env.precipitationField(null).snapshot();
                    double uniform=render(mapped,mode);
                    System.out.printf(Locale.ROOT,"mode %d mapped %.8f uniform %.8f%n",mode,regional,uniform);
                    check(Math.abs(regional/uniform-1)<1.e-5,"CPU/GPU field and regular wet glass");
                }
                if(mode==0) ref=ratio;
                else check(Math.abs(ref-ratio)<.03,"mode consistency");
            }
            System.out.println("PASS water on glass, contact, wind, shelter and two-way transport");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
