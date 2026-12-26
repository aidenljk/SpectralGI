import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Separate the direct image and the first displaced image of an emitter
 * behind a slab. Only the latter needs two internal Fresnel reflections. */
public final class WindowGhostTest {
    static final int W=32,H=24,N=W*H,SAMPLES=Integer.getInteger("samples",512);
    static final int EMITTER=5|(1<<18)|(2<<19);
    static final double IOR=1.5, CI=.8, CT=Math.sqrt(1-.36/(IOR*IOR));
    static final boolean REPORT=Boolean.getBoolean("reportOnly");
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static final ByteBuffer film=memory(N*16);

    static void face(ByteBuffer q, float x, float end, float y, int material) {
        for (int i=0;i<4;i++) q.putFloat(i<2?x:end).putFloat(y).putFloat(i==0||i==3?-5:5)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(material);
    }
    static void scene(int passes) {
        // Each traverse displaces the ray by tan(theta_t). The emitter
        // subtends less than half the distance between two distinct images.
        var q=memory(300);
        if (passes>0) {
            face(q,20,-20,1,1);
            face(q,-20,20,2,1);
        }
        float x=passes==0?3f:(float)(2.25+passes*.6/(IOR*CT));
        face(q,x+.16f,x-.16f,4,EMITTER);
        int n=q.position()/100;
        NativeBridge.offlineSection(0,0,0,q.flip(),n);
    }
    static double[] measure(int mode, int passes, boolean dispersion) throws Exception {
        scene(passes);
        float[] c=new float[32];
        c[3]=.6f;c[4]=.8f;c[6]=.8f;c[7]=-.6f;c[11]=-1;
        c[12]=.004f;c[13]=(float)W/H;c[15]=1;c[17]=1;c[18]=-1;c[23]=96;c[27]=1;
        String program="spectralgi 1\nsky=0\nkey=0\n";
        if(!dispersion) program+="index=vec3(1.33,1.5,1.31)\n";
        c=GraphicsProgram.compile(program).apply(c);
        float[] settings={0,3,1,1,0,8,dispersion?1:0,0,0,1,0,64,8,0,0,.5f,0,463+passes,Math.max(0,mode)};
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        if (mode<0) {
            NativeBridge.offlineCpuSchedule(0,SAMPLES);
            NativeBridge.offlineCpuStart(6);
            try {
                long end=System.nanoTime()+40_000_000_000L;
                while (NativeBridge.offlineCpuPasses()<SAMPLES && System.nanoTime()<end) Thread.sleep(5);
            } finally { NativeBridge.offlineCpuStop(); }
            for (int i=0;i<film.capacity();i+=8) film.putLong(i,0);
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            for(int i=0;i<SAMPLES;i+=16) NativeBridge.offlineRender(Math.min(16,SAMPLES-i),0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        var f=film.asFloatBuffer();
        double sum=0,sum2=0;
        for(int i=0;i<N;i++) {
            float n=f.get(4*i+3);
            if(n!=SAMPLES) throw new AssertionError("film "+n);
            double y=(.2126*f.get(4*i)+.7152*f.get(4*i+1)+.0722*f.get(4*i+2))/n;
            if(!Double.isFinite(y)) throw new AssertionError("nonfinite");
            sum+=y; sum2+=y*y;
        }
        return new double[]{sum/N,Math.sqrt(Math.max(0,N*sum2/(sum*sum)-1))};
    }

    static void check(int mode,boolean dispersion) throws Exception {
        var bare=measure(mode,0,dispersion);
        var direct=measure(mode,1,dispersion);
        var ghost=measure(mode,3,dispersion);
        double n=dispersion?1.51852:IOR,ct=Math.sqrt(1-.36/(n*n));
        double s=(CI-n*ct)/(CI+n*ct),p=(n*CI-ct)/(n*CI+ct),r=.5*(s*s+p*p);
        // Clear glass extinction varies weakly with wavelength. Compare
        // photopic energy with a neutral 4/mille reference per metre.
        double t=Math.exp(-.004/ct),trans=(1-r)*(1-r)*t,second=trans*r*r*t*t;
        double a=direct[0]/bare[0], b=ghost[0]/bare[0];
        System.out.printf(Locale.ROOT,
                "mode %d dispersion %s bare %.6f direct %.6f (%.6f) ghost %.8f (%.8f) CV %.5f %.5f%n",
                mode,dispersion,bare[0],a,trans,b,second,direct[1],ghost[1]);
        if(!REPORT && !(bare[0]>.1 && Math.abs(a/trans-1)<.025 && Math.abs(b/second-1)<.055 &&
                         direct[1]<.3 && ghost[1]<.32))
            throw new AssertionError("glass internal reflection energy or variance");
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,memory(4).putInt(0,-1));
            for(int mode:new int[]{0,1,-1}) {
                check(mode,false);
                check(mode,true);
            }
            System.out.println("PASS direct and reflected images through a clear slab");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
