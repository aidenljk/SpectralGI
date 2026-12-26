import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Single scattering in uniform fog, against deterministic area and distance
 * quadrature. The camera looks up alongside a downward-facing square lamp. */
public final class EquiangularTest {
    static final float L=1.5f, RHO=.58f;
    static final int W=64,H=40,N=W*H;
    static final int SAMPLES=Integer.getInteger("samples",128);
    static final int SEED=Integer.getInteger("seed",3299);
    static final boolean REPORT=Boolean.getBoolean("reportOnly");
    static ByteBuffer memory(int bytes) { return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()); }

    // For lamp point (x,L,z), camera collision (0,t,0) and separation r,
    // the projected area factor is (L-t)/r^3. Substitute u=1/r, hence
    // du=(L-t)/r^3 dt. This stays smooth as the lamp approaches the ray.
    static double reference(double offset,double half,int n) {
        double area=4*half*half, integral=0;
        for(int i=0;i<n;i++) for(int j=0;j<n;j++) {
            double x=offset+half*((2.*i+1)/n-1), z=half*((2.*j+1)/n-1);
            double d2=x*x+z*z;
            double a=1/Math.sqrt(d2+L*L), du=(1/Math.sqrt(d2)-a)/n;
            for(int k=0;k<n;k++) {
                double r=1/(a+(k+.5)*du), y=Math.sqrt(r*r-d2);
                integral+=du*Math.exp(-RHO*(L-y+r));
            }
        }
        return RHO*integral*area/(4*Math.PI*n*n);
    }

    static void panel(ByteBuffer q,float x,float y,float half,int brightness) {
        for(int i=0;i<4;i++)
            q.putFloat(x+(i==1||i==2?half:-half)).putFloat(y).putFloat(i<2?-half:half)
                    .putFloat(.5f).putFloat(.5f).putInt(0xffffff);
        q.putInt(5 | 1<<18 | brightness<<19);
    }

    static double mean(float offset,float half,float rho,int strategy,boolean cpu) throws Exception {
        return mean(offset,half,rho,strategy,cpu,-1);
    }

    static double mean(float offset,float half,float rho,int strategy,boolean cpu,float key) throws Exception {
        final boolean water=key>=0;
        var q=memory(200);
        panel(q,offset,L,half,100);
        panel(q,0,2,8,0);
        NativeBridge.offlineSection(0,0,0,q.flip(),2);
        float[] c=new float[32];
        c[4]=c[6]=c[11]=1; c[12]=.00002f; c[13]=(float)W/H;
        c[15]=-1; c[18]=-1; c[23]=32;
        String program="spectralgi 1\nsky=0\nbsdf=0\n";
        if(water) {
            c[19]=1;
            c=Environment.from(c).sky(true,2.2f).sun(0,1,0,1,0).snapshot();
            // A black ceiling blocks the key. Use the identical uniform
            // medium in both scenes to preserve the analytic reference.
            program+="key="+key+"\nwater=vec3(0,"+rho+",0)\nphase=0\n";
        } else program+="key=0\n";
        c=GraphicsProgram.compile(program).apply(c);
        float[] settings={1,3,1,1,0,0,0,0,1,0,water?0:rho,64,8,0,0,.5f,strategy,SEED,0,.05f,.75f,.3f,0,
                water?3:0,0};
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        int count=cpu?Math.max(24,SAMPLES/2):SAMPLES;
        var film=memory(N*16);
        var square=memory(N*16);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,count);
            NativeBridge.offlineCpuStart(5);
            try {
                long end=System.nanoTime()+60_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<count && System.nanoTime()<end) Thread.sleep(5);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,square,null,null);
        } else {
            for(int i=0;i<count;i+=16) NativeBridge.offlineRender(Math.min(16,count-i),0,0,W,H);
            NativeBridge.offlineRead(film,square,null,null,null);
        }
        double green=0,m2=0;
        for(int i=0;i<N;i++) {
            if(film.getFloat(16*i+12)!=count) throw new AssertionError("incomplete film");
            green+=film.getFloat(16*i+4)/(double)count/N;
            m2+=square.getFloat(16*i+4)/(double)count/N;
        }
        double relative=m2/(green*green)-1;
        System.out.printf(Locale.ROOT,"%s offset %.5g strategy %d green %.9g relative %.6g%n",
                          cpu?"CPU":"GPU",offset,strategy,green,relative);
        if(!(green>0 && Double.isFinite(green+relative))) throw new AssertionError("invalid moments");
        if(!REPORT && water && rho>0 && !"0".equals(System.getenv("SPECTRALGI_EQUI")) && !(relative<7))
            throw new AssertionError("lost nearby lamp proposal");
        return green;
    }

    static void check(double estimate,double expected,double tolerance) {
        double ratio=estimate/expected;
        System.out.printf(Locale.ROOT,"observed / integral %.7f%n",ratio);
        if(!REPORT && !(Math.abs(ratio-1)<tolerance)) throw new AssertionError("single-scattering radiance "+ratio);
    }

    public static void main(String[] args) throws Exception {
        if(SAMPLES<1 || SEED<0 || SEED>=1<<24) throw new IllegalArgumentException();
        NativeBridge.loadOffline();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,memory(4).putInt(0,-1));
            // Small emitters seen past the edge of a shadow can be
            // invisible to the light pilot even when scattering dominates.
            double wetLamp=mean(0,.5f,0,0,false,1);
            for(float offset:new float[]{.09f,.35f,1.f}) {
                float half=offset*.32f;
                double target=reference(offset,half,128);
                for(float key:new float[]{1,48})
                    check(mean(offset,half,RHO,0,false,key)/wetLamp,target,.03);
            }
            NativeBridge.offlineHdri(1,1,new float[3]);
            double lamp=mean(0,.5f,0,0,false);
            for(float offset:new float[]{.015f,.1f,1.f,6.f}) {
                float half=offset*.32f;
                double target=reference(offset,half,128);
                if(Math.abs(reference(offset,half,64)/target-1)>.0003)
                    throw new AssertionError("quadrature failed to converge");
                check(mean(offset,half,RHO,0,false)/lamp,target,.025);
                if(offset==.1f && !Boolean.getBoolean("gpuOnly")) check(mean(offset,half,RHO,0,true)/lamp,target,.03);
                if(offset==1.f || Boolean.getBoolean("allStrategies")) check(mean(offset,half,RHO,-2,false)/lamp,target,.035);
            }
            if(!REPORT) System.out.println("PASS analytic single scattering from a finite lamp");
        } finally { NativeBridge.offlineClose(); }
    }
}
