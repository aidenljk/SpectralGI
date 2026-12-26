import dev.spectralgi.NativeBridge;
import dev.spectralgi.OfflineSettings;
import dev.spectralgi.api.Lens;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.Properties;

/**
 * A uniformly radiating square 9 pixels across at z=6. Its entire
 * defocused image fits the gate. Test total flux, centre, horizontal
 * and vertical blur against analytic second moments of the aperture.
 * Then put a real occluder in front of the light. With -Dall=true,
 * isolate the t=1 strategy on a diffuse patch lit from behind the eye.
 */
public final class LensTest {
    static final int W=72,H=48,N=W*H,BLACK=5|(1<<18),WHITE=BLACK|(1<<19);
    static final float DX=.3125f,DY=-.25f;
    static final Lens lens=new Lens(1,1,180,6,17,1.6f);
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float[] view() {
        float[] c=new float[32];
        c[0]=c[1]=8; c[2]=5; c[5]=1; c[6]=-1; c[10]=1;
        c[12]=.24f; c[13]=(float)W/H; c[18]=-1; c[23]=64; c[27]=1;
        return c;
    }
    static void plane(ByteBuffer q,float z,float x,float y,int material,boolean front) {
        for(int i=0;i<4;i++) {
            int k=front?i:(4-i)%4;
            q.putFloat(8+(k<2?-x:x)).putFloat(8+(k==0||k==3?-y:y)).putFloat(5+z);
            q.putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        q.putInt(material);
    }
    static void scene(boolean stop,boolean diffuse) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,buffer(4).putInt(0,-1));
        ByteBuffer q=buffer(400);
        plane(q,6,.27f,.27f,diffuse?0:WHITE,true);
        plane(q,7,6,6,BLACK,true);
        if(stop) plane(q,1,.04f,3,BLACK,true);
        if(diffuse) plane(q,-.5f,1,1,BLACK|(32<<19),false);
        NativeBridge.offlineSection(0,0,0,q.flip(),q.remaining()/100);
    }

    static float[] settings(int mode,Lens l,boolean cpu) {
        var p=new Properties();
        p.setProperty("mode","MANUAL");
        p.setProperty("seed","217");
        p.setProperty("filterRadius",".5");
        p.setProperty("largeStep","1");
        p.setProperty("devices",cpu?"CPU":"GPU");
        var s=OfflineSettings.load(p);
        s.lens=l;
        var cfg=s.toNative(0);
        cfg[18]=mode;
        return cfg;
    }

    record Measure(double flux,double x,double y,double xx,double yy) {}

    static Measure render(int mode,Lens l,int spp,boolean cpu,int isolate) throws Exception {
        float[] cfg=settings(mode,l,cpu);
        if(isolate>0) {cfg[9]=0; cfg[16]=-isolate;}
        NativeBridge.offlineFilm(DX,DY,false);
        NativeBridge.offlineBegin(W,H,cfg,view(),null,true);
        var b=buffer(N*16);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,spp);
            NativeBridge.offlineCpuStart(6);
            long until=System.nanoTime()+180_000_000_000L;
            try {
                while(NativeBridge.offlineCpuPasses()<spp) {
                    if(System.nanoTime()>until) throw new AssertionError("CPU timeout");
                    Thread.sleep(10);
                }
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(b,null,null,null);
        } else {
            int step=mode<=1?32:1;
            for(int i=0;i<spp;i+=step) NativeBridge.offlineRender(Math.min(step,spp-i),0,0,W,H);
            NativeBridge.offlineRead(b,null,null,null,null);
        }
        double flux=0,x=0,y=0,xx=0,yy=0;
        for(int k=0;k<N;k++) {
            double q=b.getFloat(16*k+12);
            double v=(.2126*b.getFloat(16*k)+.7152*b.getFloat(16*k+4)+.0722*b.getFloat(16*k+8))/q;
            double a=k%W+.5+DX-W/2.,t=k/W+.5+DY-H/2.;
            if(!Double.isFinite(v) || q<=0) throw new AssertionError("Invalid film");
            flux+=v; x+=a*v; y+=t*v; xx+=v*a*a; yy+=v*t*t;
        }
        System.out.printf(Locale.ROOT,"%s mode %d strategy %d D %.2f f/%.2f flux %.5f centre %+.4f %+.4f moments %.4f %.4f%n",
                cpu?"CPU":"GPU",mode,isolate,l.focus(),l.fNumber(),flux,x/flux,y/flux,xx/flux,yy/flux);
        return new Measure(flux,x/flux,y/flux,xx/flux,yy/flux);
    }

    static void check(Measure m,Lens l,double tolerance,boolean checkFlux) {
        double r=l.enabled()?.0005*l.focalLength(.24,1.5)/l.fNumber()*100*(1./l.focus()-1./6):0;
        double q=l.blades()==0?.25:(2+Math.cos(2*Math.PI/l.blades()))/12;
        double xx=82./12+q*r*r*l.squeeze(), yy=82./12+q*r*r/l.squeeze();
        if(!(Math.abs(m.x)<10*tolerance && Math.abs(m.y)<10*tolerance &&
                Math.abs(m.xx/xx-1)<tolerance && Math.abs(m.yy/yy-1)<tolerance &&
                (!checkFlux || Math.abs(m.flux/81-1)<tolerance)))
            throw new AssertionError("Expected flux 81, moments "+xx+", "+yy);
    }

    // Integrate the horizontal marginal of a uniform disc independently.
    // At the blocker the x coordinate is 5/6 pupil + 1/6 source.
    static double visible() {
        double vis=0, total=0;
        for(int i=0;i<4096;i++) {
            double u=(i+.5)/2048-1, d=Math.sqrt(1-u*u), k=u*.1*5./6;
            double overlap=Math.max(0,Math.min(.04,k+.045)-Math.max(-.04,k-.045));
            vis+=d*(1-overlap/.09); total+=d;
        }
        return vis/total;
    }

    public static void main(String[] args) throws Exception {
        boolean all=Boolean.getBoolean("all");
        NativeBridge.loadOffline();
        try {
            scene(false,false);
            Lens disc=lens.aperture(0,0,1);
            for(Lens l:new Lens[]{Lens.PINHOLE,lens.focusAt(6),lens,disc})
                check(render(0,l,192,false,0),l,.025,true);
            check(render(0,lens,128,true,0),lens,.04,true);
            check(render(2,lens,128,false,0),lens,.05,true);
            if(all) {
                for(int mode:new int[]{1,3,4,5,6,7})
                    check(render(mode,lens,mode==6?64:128,false,0),lens,.075,true);
                check(render(2,lens,96,true,0),lens,.06,true);
            }
            scene(true,false);
            double visibility=render(0,disc,384,false,0).flux/81;
            System.out.printf(Locale.ROOT,"Visibility %.6f expected %.6f%n",visibility,visible());
            if(!(Math.abs(visibility-visible())<.015)) throw new AssertionError("Pupil occlusion");
            if(all) {
                scene(false,true);
                Measure nee=render(2,lens,192,false,6), splat=render(2,lens,1024,false,7);
                check(nee,lens,.07,false);
                check(splat,lens,.10,false);
                if(!(Math.abs(splat.flux/nee.flux-1)<.1)) throw new AssertionError("Light tracing mismatch");
            }
            System.out.println("PASS lens energy, focus, point spread and foreground visibility");
        } finally {
            NativeBridge.offlineFilm(0,0,false);
            NativeBridge.offlineClose();
        }
    }
}
