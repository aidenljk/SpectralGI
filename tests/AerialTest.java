import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.HeightFog;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Camera-to-wall transfer against a column quadrature and a full
 * detector integral, independent of the sampling and film kernels. */
public final class AerialTest {
    static final int WIDTH=48,HEIGHT=32,SAMPLES=128;
    static final Vec3 FORWARD=new Vec3(0,0,1);
    static final float[] NM={400,450,550,650,750,820,655.6f,656.46f,657.4f};
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String text) { if(!ok) throw new AssertionError(text); }

    static SceneSnapshot scene(int distance,boolean enabled,boolean roof,String program) {
        SceneSnapshot s=new SceneSnapshot();
        float[] c=s.camera;
        c[0]=8; c[1]=85; c[2]=4; c[5]=1; c[6]=-1; c[10]=1;
        c[12]=.0001f; c[13]=1.5f; c[18]=1; c[23]=Math.max(64,2*distance); c[27]=1;
        s.camera=Environment.from(c).sun(.8660254f,.5f,0,1,0).sky(true,2.2f)
                .clouds(false,0,192,62,1).night(0,0).aerialPerspective(enabled).snapshot();
        if(!program.isEmpty()) s.camera=GraphicsProgram.compile("spectralgi 1\n"+program).apply(s.camera);
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=buffer(4).putInt(0,-1);
        ByteBuffer wall=buffer(100);
        for(int i=0;i<4;i++) wall.putFloat(i<2?0:16).putFloat(i==0||i==3?0:16)
                .putFloat((4+distance)&15).putFloat(.5f).putFloat(.5f).putInt(0xff000000);
        s.sections.add(new SceneSnapshot.Section(0,5,(4+distance)>>4,1,wall.putInt(5|(1<<18)).flip()));
        if(roof) {
            ByteBuffer cover=buffer(100);
            for(int i=0;i<4;i++) cover.putFloat(i<2?0:16).putFloat(1).putFloat(i==0||i==3?0:16)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
            s.sections.add(new SceneSnapshot.Section(0,6,0,1,cover.putInt(0).flip()));
        }
        return s;
    }

    // 16,384 midpoint intervals on a spherical shell, in double precision.
    static double transmission(double nm,int blocks) {
        double x=nm*.001, q=x*x;
        double r=.002152*(1.0455996-341.29061/q-.90230850*q)/(1+.0027059889/q-85.968563*q)/8;
        double m=.0044*1.5*Math.pow(550/nm,1.3);
        double dt=blocks*.001/16384,sum=0;
        for(int i=0;i<16384;i++) {
            double h=Math.hypot(6360.025,(i+.5)*dt)-6360;
            sum+=r*Math.exp(-h/8)+m*Math.exp(-h/1.2);
        }
        return Math.exp(-sum*dt);
    }

    static double spectrum(int distance,boolean enabled,boolean roof,String edit) {
        try(var scene=RayScene.open(scene(distance,enabled,roof,edit))) {
            var b=new RayBatch(2*NM.length);
            for(float nm:NM) {
                scene.primary(b,FORWARD,nm,31,0);
                b.step(scene.eye(),FORWARD,nm,31,0,0,RayBatch.LOOK);
            }
            scene.trace(b);
            double max=0;
            boolean model=enabled && edit.isEmpty();
            for(int i=0;i<NM.length;i++) {
                var a=b.get(2*i);
                var other=b.get(2*i+1);
                check(a.event()==RayBatch.Event.SURFACE && a.kind()==5 && a.radiance()==0,"black wall");
                check(Math.abs(a.distance()-distance)<.0005,"depth");
                check(other.aerialRadiance()==0 && other.segment()==1 && other.keyHitPdf()==0,"secondary transfer");
                check(a.foregroundT()==a.segment() && a.keyHitPdf()==0,"camera throughput");
                double target=model?transmission(NM[i],distance):1;
                max=Math.max(max,Math.abs(a.segment()-target));
                check(Float.isFinite(a.aerialRadiance()) && a.aerialRadiance()>=0,"bad source");
                if(!model || roof) check(a.aerialRadiance()==0,"source leak");
            }
            System.out.printf(Locale.ROOT,"range %d active %b roof %b transmission error %.9g scatter %.9g%n",
                    distance,model,roof,max,b.get(4).aerialRadiance());
            check(max<1.8e-6,"optical depth");
            if(model && !roof) {
                check(b.get(2).segment()<b.get(4).segment() && b.get(4).segment()<b.get(6).segment(),"colour");
                check(b.get(14).aerialRadiance()<.45*Math.min(b.get(12).aerialRadiance(),b.get(16).aerialRadiance()),
                        "missing solar line");
            }
            return b.get(4).aerialRadiance();
        }
    }

    // Both an escape and a distant hit can lie beyond a transmitting
    // filter. Compare their first-segment source with the 32 m wall.
    static void filteredCamera(double reference) {
        final double t=transmission(550,32);
        for(boolean wall:new boolean[]{false,true}) {
            var snapshot=scene(480,true,false,"");
            if(!wall) snapshot.sections.clear();
            ByteBuffer film=buffer(100);
            for(int i=0;i<4;i++) film.putFloat(i<2?0:16).putFloat(i==0||i==3?0:16)
                    .putFloat(4).putFloat(.5f).putFloat(.5f).putInt(-1);
            snapshot.sections.add(new SceneSnapshot.Section(0,5,2,1,film.putInt(7).flip()));
            try(var scene=RayScene.open(snapshot)) {
                var b=new RayBatch(32);
                for(int seed=31;seed<47;++seed) {
                    scene.primary(b,FORWARD,550,seed,0);
                    b.step(scene.eye(),FORWARD,550,seed,0,0,RayBatch.LOOK);
                }
                scene.trace(b);
                int passed=0;
                for(int i=0;i<b.size();i+=2) {
                    var a=b.get(i);
                    var other=b.get(i+1);
                    check(a.event()==other.event(),"camera changed the transmitted event");
                    check(Math.abs(a.foregroundT()-t)<1.8e-6,"filter distance");
                    check(Math.abs(a.aerialRadiance()-reference)<2.e-4*reference,"filter source");
                    check(other.foregroundT()==1 && other.aerialRadiance()==0,"secondary film source");
                    check(Math.abs(a.segment()-other.segment()*t)<1.8e-6,"filtered segment");
                    if(a.event()==RayBatch.Event.FILM) continue; // sampled reflection
                    check(a.event()==(wall?RayBatch.Event.SURFACE:RayBatch.Event.SKY),"filter endpoint");
                    if(wall) check(Math.abs(a.distance()-480)<.005,"filter changed hit distance");
                    else check(a.radiance()==other.radiance() && a.keyHitPdf()==other.keyHitPdf(),
                               "filter changed sky response");
                    ++passed;
                }
                check(passed>0,"no filter transmission");
            }
        }
    }

    // The captured aperture can hide the last patch of a sparse landscape.
    // It must leave the geometry observable and other ray origins untouched.
    static SceneSnapshot bounded(int distance) {
        var s=scene(distance,false,false,"");
        float[] ranges=new float[24];
        java.util.Arrays.fill(ranges,300);
        ranges[6]=500;
        s.camera=Environment.from(s.camera).landscape(ranges).snapshot();
        return s;
    }
    // The camera sees the sky beyond its last terrain column. It
    // still looks through the same fog in front of a distant wall.
    static double horizon(boolean wall,int flags,float density) {
        var s=bounded(550);
        s.camera=Environment.from(s.camera).heightFog(density>0?
                new HeightFog(density,85,2,.5f):null).snapshot();
        if(!wall) {
            var far=s.sections.get(0);
            s.sections.set(0,new SceneSnapshot.Section(0,5,-far.z(),1,far.quads()));
        }
        s.uploadRealtime();
        ByteBuffer p=buffer(WIDTH*HEIGHT*16);
        for(int i=0;i<256;i++) NativeBridge.render(0,WIDTH,HEIGHT,s.camera,flags,6,0);
        NativeBridge.readLinear(p);
        double y=0;
        for(int i=0;i<WIDTH*HEIGHT;i++) y+=p.getFloat(16*i+4);
        return y/(WIDTH*HEIGHT);
    }

    static void fogAtHorizon() {
        for(int flags:new int[]{1|32,1|32|NativeBridge.SPECTRAL_WALK}) {
            double clear=horizon(true,flags,0);
            for(float density:new float[]{.005f,.018f}) {
                double sky=horizon(false,flags,density),wall=horizon(true,flags,density);
                System.out.printf(Locale.ROOT,"horizon flags=%d density=%.3f sky=%.7f boundary=%.7f%n",
                        flags,density,sky,wall);
                check(sky>clear*1.1 && Math.abs(wall/sky-1)<.02,"fog lost at terrain edge");
            }
        }
    }

    static void aperture() {
        for(int length:new int[]{300,410,425,455,495,500,550}) {
            double t=Math.clamp((length/500.-.82)/.18,0,1);
            double fade=t*t*(3-2*t);
            try(var scene=RayScene.open(bounded(length))) {
                var batch=new RayBatch(3*NM.length);
                for(float nm:NM) {
                    scene.primary(batch,FORWARD,nm,41,0);
                    batch.step(scene.eye(),FORWARD,nm,41,0,0,RayBatch.LOOK);
                    batch.step(new Vec3(28,85,4),FORWARD,nm,41,0,0,RayBatch.LOOK);
                }
                scene.trace(batch);
                for(int i=0;i<NM.length;i++) {
                    var hit=batch.get(3*i);
                    var raw=batch.get(3*i+1);
                    var sky=batch.get(3*i+2);
                    check(hit.event()==RayBatch.Event.SURFACE && raw.event()==hit.event() &&
                            sky.event()==RayBatch.Event.SKY && sky.radiance()>0,"extent endpoints");
                    check(hit.distance()==raw.distance() && raw.segment()==1 && raw.aerialRadiance()==0,
                            "non-camera transfer");
                    check(Math.abs(hit.foregroundT()+fade-1)<.00001,"aperture throughput");
                    check(Math.abs(hit.aerialRadiance()/sky.radiance()-fade)<.00001,"aperture source");
                }
            }
        }
    }

    static double[] integral(SceneSnapshot s) {
        double[] rgb=new double[3];
        try(var scene=RayScene.open(s)) {
            var b=new RayBatch(18801);
            for(int i=0;i<=18800;i++) scene.primary(b,FORWARD,360+i*.025f,0,0);
            scene.trace(b);
            for(int i=0;i<b.size();i++) {
                var hit=b.get(i);
                double weight=hit.aerialRadiance()*(i==0 || i==18800?.0125:.025);
                var c=hit.observer();
                rgb[0]+=c.x()*weight; rgb[1]+=c.y()*weight; rgb[2]+=c.z()*weight;
            }
        }
        System.out.printf(Locale.ROOT,"integral %.9g %.9g %.9g%n",rgb[0],rgb[1],rgb[2]);
        return rgb;
    }

    // Only the air between the eye and the first pane emits light. Trap
    // reflection and transmission on distinct black walls. The compact live
    // stack restarts the event counter for both the reflection and the three
    // refracted siblings. Neither gets a second camera source.
    static void splitWindow() throws Exception {
        var s=scene(160,true,false,"");
        for(int z:new int[]{36,-60}) {
            ByteBuffer plane=buffer(100);
            for(int i=0;i<4;i++) plane.putFloat(i<2?0:16).putFloat(i==0||i==3?0:16)
                    .putFloat(z&15).putFloat(.5f).putFloat(.5f).putInt(0xff000000);
            s.sections.add(new SceneSnapshot.Section(0,5,z>>4,1,plane.putInt(z>0?1:5|(1<<18)).flip()));
        }
        double[] expected=integral(scene(32,true,false,""));
        film(s,-3,expected,false);
        film(s,-3,expected,true);
    }

    static void film(SceneSnapshot s,int mode,double[] reference) throws Exception {
        film(s,mode,reference,false);
    }
    static void film(SceneSnapshot s,int mode,double[] reference,boolean dispersion) throws Exception {
        int n=WIDTH*HEIGHT;
        ByteBuffer p=buffer(n*16);
        if(mode==-1 || mode==-3) {
            s.uploadRealtime();
            int flags=1|32|(mode==-3?NativeBridge.SPECTRAL_WALK:0)|(dispersion?4:0);
            for(int i=0;i<(mode==-1?2:SAMPLES);++i) NativeBridge.render(0,WIDTH,HEIGHT,s.camera,flags,4,0);
            NativeBridge.readLinear(p);
        } else {
            s.uploadOffline();
            float[] cfg={0,3,1,1,0,8,0,0,0,1,0,0,1,0,.012f,.5f,0,71,Math.max(0,mode),.05f,.75f,.3f,0};
            NativeBridge.offlineBegin(WIDTH,HEIGHT,cfg,s.camera,null,true);
            if(mode==-2) {
                NativeBridge.offlineCpuSchedule(0,SAMPLES);
                NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+60_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<SAMPLES && System.nanoTime()<end) Thread.sleep(10);
                    check(NativeBridge.offlineCpuPasses()==SAMPLES,"CPU time out");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(p,null,null,null);
            } else {
                int step=mode<2?8:1;
                for(int i=0;i<SAMPLES;i+=step) NativeBridge.offlineRender(step,0,0,WIDTH,HEIGHT);
                NativeBridge.offlineRead(p,null,null,null,null);
            }
        }
        double[] q=new double[3];
        double worst=0;
        for(int i=0;i<n;i++) {
            float count=mode==-1 || mode==-3?1:p.getFloat(i*16+12);
            check(count>0 && Float.isFinite(count),"film incomplete");
            for(int k=0;k<3;k++) q[k]+=p.getFloat(16*i+4*k)/(count*n);
        }
        for(int k=0;k<3;k++) worst=Math.max(worst,Math.abs(q[k]/reference[k]-1));
        System.out.printf(Locale.ROOT,"mode %d RGB %.9g %.9g %.9g max %.5f%n",mode,q[0],q[1],q[2],worst);
        check(worst<(mode==-1?.072:mode>1?.06:.012),"film");
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            if(Boolean.getBoolean("split")) {
                splitWindow();
                System.out.println("PASS camera air on the reflected and dispersed branches");
                return;
            }
            double near=spectrum(32,true,false,""),mid=spectrum(480,true,false,""),far=spectrum(1200,true,false,"");
            check(near>0 && mid>14*near && far>2.4*mid && far<2.51*mid,"path length");
            filteredCamera(near);
            spectrum(8,true,true,"");
            spectrum(480,false,false,"");
            spectrum(480,true,false,"sky=0");
            aperture();
            if(!Boolean.getBoolean("queries")) {
                fogAtHorizon();
                splitWindow();
            }
            for(var s:new SceneSnapshot[]{scene(480,true,false,""),bounded(455)}) {
                var rgb=integral(s);
                if(!Boolean.getBoolean("queries"))
                    for(int mode:Boolean.getBoolean("all")?new int[]{0,-2,-1,-3,1,2,3,4,5,7,6}:new int[]{0,-2,-1,-3})
                        film(s,mode,rgb);
            }
            System.out.println("PASS finite spectral atmosphere and camera ownership");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
