import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Locale;

/** The guide-only programs must agree with the first hit of the full
 * path tracer. Exercise both cold starts and switches between pipelines,
 * including a nonzero cinema film shift and a moving previous camera. */
public final class CameraGuidesTest {
    static final int W=Integer.getInteger("width",192), H=Integer.getInteger("height",108);
    static final int RUNS=Integer.getInteger("runs",2);
    static final int N=W*H;
    static final String[] NAMES={"sum","moment","albedo","normal","flowDepth","spec"};
    static final boolean REPORT=Boolean.getBoolean("report");
    static ByteBuffer[] read() {
        var b=new ByteBuffer[NAMES.length];
        for(int j=0;j<b.length;j++) b[j]=ByteBuffer.allocateDirect(N*16).order(ByteOrder.nativeOrder());
        NativeBridge.offlineRead(b[0],b[1],b[2],b[3],b[4]);
        NativeBridge.offlineReadSpecular(b[5]);
        return b;
    }
    static void check(ByteBuffer[] film, int samples, int guides) {
        for(int k=0;k<film.length;k++) {
            var f=film[k].asFloatBuffer();
            for(int i=0;i<4*N;i++) {
                if(!Float.isFinite(f.get(i))) throw new AssertionError(NAMES[k]+" nonfinite");
                if(k<2 && samples==0 && f.get(i)!=0) throw new AssertionError("guide pass wrote "+NAMES[k]);
                if(k<4 && i%4==3 && f.get(i)!=(k<2?samples:guides))
                    throw new AssertionError("count "+NAMES[k]+" "+f.get(i));
            }
        }
    }
    static void compare(ByteBuffer[] a,ByteBuffer[] b) {
        for(int k=2;k<a.length;k++) {
            if(a[k].equals(b[k])) continue;
            var va=a[k].asFloatBuffer();
            var vb=b[k].asFloatBuffer();
            int pixels=0;
            double err=0,max=0;
            for(int i=0;i<N;i++) {
                boolean changed=false;
                for(int c=0;c<4;c++) {
                    double d=Math.abs(va.get(4*i+c)-vb.get(4*i+c))/(k==4?1:32);
                    changed|=d>0;
                    max=Math.max(max,d); err+=d;
                }
                if(changed) pixels++;
            }
            System.out.printf(Locale.ROOT,"%s %d/%d differ MAE %.10g max %.10g%n",NAMES[k],pixels,N,err/(4*N),max);
            if(!REPORT && max>1e-5) throw new AssertionError("guide difference "+NAMES[k]);
        }
    }
    static void scene(Path path) throws Exception {
        var s=SceneSnapshot.load(path);
        s.camera[13]=(float)W/H;
        float[] previous=s.camera.clone();
        previous[0]+=.25f; previous[1]-=.04f;
        float[] settings={0,3,1,1,0,8,1,1,1,1,0,64,8,.75f,.012f,1.5f,0,7351,0,.05f,.75f,.3f,0,
                          s.cameraMedium&65535,s.cameraMedium>>>16,0,1};
        if(Boolean.getBoolean("lens")) {
            var job=dev.spectralgi.OfflineSettings.photo();
            job.lens=new dev.spectralgi.api.Lens(2.1f,1,85,7,8,.85f);
            float[] lens=job.toNative(s.cameraMedium);
            System.arraycopy(settings,0,lens,0,settings.length);
            lens[33]=4.5f; // previous focus
            settings=lens;
        }
        s.uploadOffline();
        NativeBridge.offlineFilm(-.23f,.17f,true);
        System.out.println("scene "+path.getFileName());
        for(int trial=0;trial<RUNS;trial++) {
            settings[17]=7351+trial*173;
            settings[26]=1;
            NativeBridge.offlineBegin(W,H,settings,s.camera,previous,true);
            long start=System.nanoTime();
            NativeBridge.offlineAov();
            double elapsed=(System.nanoTime()-start)*1.e-6;
            var a=read();
            check(a,0,32);
            if(NativeBridge.offlinePasses()!=0) throw new AssertionError("advanced seed");
            settings[26]=0;
            NativeBridge.offlineBegin(W,H,settings,s.camera,previous,true);
            double ms=0;
            for(int i=0;i<4;i++) ms+=NativeBridge.offlineRender(8,0,0,W,H);
            var b=read();
            check(b,32,32);
            System.out.printf(Locale.ROOT,"%d guides wall %.3f ms walk GPU %.3f ms%n",trial,elapsed,ms);
            compare(a,b);
            NativeBridge.offlineAov();
            var repeat=read();
            check(repeat,32,64);
            if(!b[0].equals(repeat[0]) || !b[1].equals(repeat[1]) || NativeBridge.offlinePasses()!=32)
                throw new AssertionError("modified film or seed");
        }
    }
    public static void main(String[] args) throws Exception {
        if(args.length==0 || RUNS<1) throw new IllegalArgumentException("scene required");
        NativeBridge.loadOffline();
        try { for(String arg:args) scene(Path.of(arg)); }
        finally { NativeBridge.offlineClose(); }
        System.out.println(REPORT?"Guide measurements complete":"PASS camera guides");
    }
}
