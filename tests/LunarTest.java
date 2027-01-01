import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A quarter moon seen directly and over a white floor at fixed game strength.
 * The two halves must have equal proposal density even on the dark side. */
public final class LunarTest {
    static final int W=64,H=36,N=W*H;
    static final Vec3 LEFT=new Vec3(.0024f,1,0).unit(), RIGHT=new Vec3(-.0024f,1,0).unit();
    static ByteBuffer bytes(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String label) { if(!ok) throw new AssertionError(label); }

    static float[] camera(int phase,boolean floor) {
        float[] c=new float[32];
        c[0]=c[2]=8; c[1]=75;
        c[3]=floor?0:LEFT.x(); c[4]=floor?-1:LEFT.y();
        c[6]=floor?-1:-LEFT.y(); c[7]=floor?0:LEFT.x(); c[11]=floor?1:-1;
        c[12]=floor?.35f:.0000003f; c[13]=(float)W/H; c[23]=400; c[27]=.0004f;
        c=Environment.from(c).sky(true,2.2f).sun(0,-1,0,0,1)
                .night(0,0).moonPhase(phase).snapshot();
        check(Environment.from(c).moonPhase()==phase,"phase round trip");
        return GraphicsProgram.compile("spectralgi 1\nsky = 0").apply(c);
    }

    static SceneSnapshot source(int phase) {
        var s=new SceneSnapshot();
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=bytes(4).putInt(0,-1);
        var q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?-20:20).putFloat(9).putFloat(i==0||i==3?-20:20)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0,4,0,1,q.putInt(0).flip()));
        s.camera=camera(phase,false);
        return s;
    }

    static double probe(SceneSnapshot s,int phase) {
        try(var scene=RayScene.open(s)) {
            var rays=new RayBatch(5000);
            scene.primary(rays,LEFT,550,1,0);
            scene.primary(rays,RIGHT,550,1,0);
            scene.primary(rays,LEFT,656.475f,1,0);
            scene.primary(rays,LEFT,655,1,0);
            scene.primary(rays,new Vec3(.005f,1,0).unit(),550,1,0);
            for(int i=0;i<4700;i++) scene.primary(rays,LEFT,360+(i+.5f)*.1f,1,0);
            scene.trace(rays);
            var left=rays.get(0);
            var right=rays.get(1);
            double l=left.keyRadiance(),r=right.keyRadiance();
            check(rays.get(4).keyHitPdf()==0 && rays.get(4).keyRadiance()==0,"outside cone");
            check(left.keyHitPdf()==right.keyHitPdf(),"asymmetric density");
            double green=0;
            for(int i=5;i<rays.size();i++) green+=.1*rays.get(i).keyRadiance()*rays.get(i).observer().y();
            double line=rays.get(2).keyRadiance()/Math.max(1.e-9,rays.get(3).keyRadiance());
            System.out.printf("phase %d left %.6f right %.6f pdf %.2f line %.5f G %.6f%n",
                    phase,l,r,left.keyHitPdf(),line,green);
            if(phase==4) check(l==0 && r==0 && left.keyHitPdf()==0,"direct new moon");
            else {
                check(left.keyHitPdf()>1000,"missing proposal");
                if(phase<0) check(l>0 && r==l && line>.98,"legacy disc");
                else if(phase==6) check(l==0 && r>1,"first quarter");
                else check(l>1 && r==0 && line>.1 && line<.6,"last quarter and H-alpha");
            }
            return green;
        }
    }

    // Stratify solid angle, including a ring just outside the intended
    // cone. A larger disc changes the light PDF and the visible limb but
    // must not change the total power at fixed phase and beam strength.
    static double[] disc(int phase,float diameter) {
        var s=source(phase);
        s.camera=Environment.from(s.camera).moonDiameter(diameter).snapshot();
        double half=Math.toRadians(.5*diameter),om=1-Math.cos(half),solid=2*Math.PI*om;
        try(var scene=RayScene.open(s)) {
            int n=32768;
            var rays=new RayBatch(n+2);
            for(int i=0;i<n;i++) {
                double h=om*(i+.5)/n,r=Math.sqrt(h*(2-h)),t=i*2.399963229728653;
                var d=new Vec3((float)(r*Math.cos(t)),(float)(1-h),(float)(r*Math.sin(t)));
                scene.primary(rays,d,550,17,0);
            }
            for(double f:new double[]{.998,1.002}) {
                var d=new Vec3((float)Math.sin(f*half),(float)Math.cos(f*half),0);
                scene.primary(rays,d,550,17,0);
            }
            scene.trace(rays);
            double sum=0;
            double p=rays.get(n).keyHitPdf();
            check(p>0 && rays.get(n+1).keyHitPdf()==0 && rays.get(n+1).keyRadiance()==0,"disc edge");
            for(int i=0;i<n;i++) {
                check(rays.get(i).keyHitPdf()==p,"density inside resized cone");
                sum+=rays.get(i).keyRadiance();
            }
            System.out.printf(Locale.ROOT,"phase %d diameter %.7f solid %.9g pdf %.8g mass %.8g beam550 %.9g%n",
                    phase,diameter,solid,p,p*solid,solid*sum/n);
            return new double[]{p*solid,solid*sum/n};
        }
    }

    static void resized() {
        for(int phase:new int[]{-1,0,2,7}) {
            double[] old=disc(phase,Environment.LEGACY_MOON_DIAMETER);
            for(float d:new float[]{.1f,1.25f,4,Environment.GAME_MOON_DIAMETER,Environment.VANILLA_MOON_DIAMETER,Environment.MAX_MOON_DIAMETER}) {
                double[] next=disc(phase,d);
                check(Math.abs(next[0]/old[0]-1)<2.e-5,"lunar mixture changed");
                check(Math.abs(next[1]/old[1]-1)<.001,"lunar power changed");
            }
        }
    }

    static double mean(ByteBuffer film,boolean live) {
        double sum=0;
        for(int i=0;i<N;i++) {
            double weight=film.getFloat(i*16+12);
            check(weight>0,"partial film");
            sum+=film.getFloat(i*16+4)/(live?1:weight);
        }
        return sum/N;
    }
    static double live(float[] c,int flags) {
        for(int i=0;i<(flags==37?4:96);i++) NativeBridge.render(0,W,H,c,flags,8,0);
        ByteBuffer film=bytes(N*16);
        NativeBridge.readLinear(film);
        return mean(film,true);
    }
    static double photo(float[] c,boolean cpu,int mode) throws Exception {
        int n=cpu?96:256;
        float[] cfg={0,3,1,1,0,8,1,0,0,1,0,0,1,0,.012f,.5f,0,7,mode,.05f,.75f,.3f,0};
        NativeBridge.offlineBegin(W,H,cfg,c,null,true);
        ByteBuffer film=bytes(N*16);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,n);
            NativeBridge.offlineCpuStart(4);
            try {
                long end=System.nanoTime()+60_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<n && System.nanoTime()<end) Thread.sleep(10);
                check(NativeBridge.offlineCpuPasses()==n,"CPU timeout");
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            int step=mode<2?16:1;
            for(int i=0;i<n;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        return mean(film,false);
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        for(int p=0;p<8;p++) {
            var e=Environment.from(new float[32]).stellarSky(true).perceptualDisplay(true);
            var before=e.snapshot();
            check(java.util.Arrays.equals(before,e.moonPhase(p).moonPhase(-1).snapshot()),"lost other features");
        }
        for(int p:new int[]{-2,8}) {
            try { camera(p,false); throw new AssertionError("bad phase"); }
            catch(IllegalArgumentException expected) {}
        }
        var s=source(2);
        try {
            double ref=probe(s,2);
            for(int p:new int[]{6,4,-1}) probe(source(p),p);
            resized();
            NativeBridge.load();
            s.uploadRealtime();
            double rgb=live(s.camera,37),spectral=live(s.camera,37|NativeBridge.SPECTRAL_WALK);
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,s.atlas);
            NativeBridge.offlineSection(0,4,0,s.sections.get(0).quads(),1);
            double gpu=photo(s.camera,false,0),cpu=photo(s.camera,true,0);
            System.out.printf("green integral %.6f live %.6f packet %.6f GPU %.6f CPU %.6f%n",ref,rgb,spectral,gpu,cpu);
            for(double value:new double[]{rgb,spectral,gpu,cpu})
                check(Math.abs(value/ref-1)<.012,"radiance mismatch");
            double full=photo(camera(0,true),false,0);
            check(full>.001,"floor is dark");
            for(float diameter:new float[]{1.25f,Environment.GAME_MOON_DIAMETER,Environment.VANILLA_MOON_DIAMETER}) {
                float[] enlarged=Environment.from(camera(2,true)).moonDiameter(diameter).snapshot();
                double newGpu=photo(enlarged,false,0),newCpu=photo(enlarged,true,0);
                System.out.printf(Locale.ROOT,"%.2f deg floor / legacy GPU %.7f CPU %.7f%n",diameter,newGpu/full,newCpu/full);
                check(Math.abs(newGpu/full-1)<.025 && Math.abs(newCpu/full-1)<.025,"resized floor irradiance");
            }
            for(int p:new int[]{1,2,3,4,5,6,7}) {
                double ratio=photo(camera(p,true),false,0)/full;
                System.out.printf("phase %d / full %.6f%n",p,ratio);
                check(Math.abs(ratio-(p==4?0:1))<.025,"irradiance");
            }
            if(Boolean.getBoolean("all")) for(int m:new int[]{1,2,3,4,5,7,6}) {
                double ratio=photo(camera(2,true),false,m)/full;
                System.out.printf("mode %d quarter / full PT %.6f%n",m,ratio);
                check(Math.abs(ratio-1)<(m==6?.15:.06),"integrator "+m);
            }
            System.out.println("PASS lunar radiance, density and energy");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
