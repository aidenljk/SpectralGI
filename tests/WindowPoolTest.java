import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.HeightFog;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Sample the same shallow pool with and without a parallel window.
 * The skylight above it is much brighter than the submerged floor.
 * Score temporal variance per pixel, before exposure or reconstruction. */
public final class WindowPoolTest {
    private static final int W=112,H=64,N=W*H;
    private static final int FRAMES=Integer.getInteger("frames",80);
    private static final int BOUNCES=Integer.getInteger("bounces",6);
    private static final boolean REPORT=Boolean.getBoolean("reportOnly");
    private static final int GLOW=5|(1<<18);
    private static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    private static final ByteBuffer PIXELS=bytes(16*N);

    private static void face(ByteBuffer q,float offset,boolean vertical,boolean flip,int material,int rgb) {
        for(int v=0;v<4;++v) {
            int i=flip?3-v:v;
            q.putFloat(i<2?-32:32);
            float a=(i==1 || i==2)?32:-32;
            q.putFloat(vertical?a:offset).putFloat(vertical?offset:a);
            q.putFloat(.5f).putFloat(.5f).putInt(rgb);
        }
        q.putInt(material);
    }

    private static float[] scene(boolean glass,boolean fog,int strength,float haze) {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
        var q=bytes(700);
        face(q,0,false,false,3,-1);
        face(q,-.05f,false,false,GLOW|(1<<19),-1);
        face(q,4,false,true,GLOW|(strength<<19),-1);
        face(q,-2,true,true,GLOW|(1<<19),-1);
        if(glass) {
            face(q,0,true,false,1,-1);
            face(q,.125f,true,true,1,-1);
        }
        int count=q.position()/100;
        NativeBridge.section(0,0,0,q.flip(),count);
        float[] c=new float[32];
        c[1]=2; c[2]=-1; c[4]=-.5f; c[5]=(float)Math.sqrt(.75);
        c[6]=-1; c[10]=c[5]; c[11]=-c[4]; c[12]=.025f; c[13]=(float)W/H;
        c[15]=c[18]=-1; c[23]=96; c[27]=c[29]=1;
        var e=Environment.from(c).haze(haze);
        if(fog) e.heightFog(new HeightFog(.025f,32,4,.4f));
        return e.snapshot();
    }

    private record Stats(double mean,double cv,double peak) {}
    private static Stats measure(boolean glass,boolean fog,int strength,int flags) {
        return measure(glass,fog,strength,flags,0,BOUNCES);
    }
    private static Stats measure(boolean glass,boolean fog,int strength,int flags,float haze,int bounces) {
        var c=scene(glass,fog,strength,haze);
        double sq=0,avg=0,first=0,max=0;
        double[] sum=new double[N];
        double[] times=new double[FRAMES];
        double energy=0,tail=0;
        var f=PIXELS.asFloatBuffer();
        for(int i=-12;i<FRAMES;++i) {
            double ms=NativeBridge.render(0,W,H,c,flags,bounces,0);
            if(i<0 && i!=-12) continue;
            if(i>=0) times[i]=ms;
            NativeBridge.readLinear(PIXELS);
            for(int j=0;j<N;++j) {
                double y=.2126*f.get(j*4)+.7152*f.get(j*4+1)+.0722*f.get(j*4+2);
                if(!(Double.isFinite(y) && (y>=0 || (flags&NativeBridge.SPECTRAL_WALK)!=0)))
                    throw new AssertionError("invalid sample "+y);
                if(i<0) { first+=y/N; continue; }
                sum[j]+=y;
                sq+=y*y;
                energy+=y;
                if(y>20) tail+=y;
                max=Math.max(max,y);
            }
        }
        for(double s:sum) { avg+=s; sq-=s*s/FRAMES; }
        avg/=N*FRAMES;
        double cv=Math.sqrt(Math.max(0,sq)/(N*(FRAMES-1)))/avg;
        java.util.Arrays.sort(times);
        System.out.printf(Locale.ROOT,
            "flags %d pane %s mist %s source %d first %.7g mean %.7g cv %.7g max %.7g tail %.6g ms %.5f%n",
            flags,glass,fog,strength,first,avg,cv,max,tail/energy,times[FRAMES/2]);
        if(!REPORT && !(avg>0 && Math.abs(first/avg-1)<.1)) throw new AssertionError("queue demand");
        return new Stats(avg,cv,max);
    }
    public static void main(String[] args) {
        if(!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE"))) throw new IllegalArgumentException("raw samples required");
        NativeBridge.load();
        try {
            for(String mode:System.getProperty("flags","5").split(",")) {
                int flags=Integer.parseInt(mode);
                Stats open=measure(false,false,16,flags);
                Stats pane=measure(true,false,16,flags);
                Stats dim=measure(true,false,1,flags);
                Stats mist=measure(true,true,16,flags);
                if(REPORT) continue;
                if(!(Math.abs(pane.mean/open.mean-1)<.12 && pane.mean>dim.mean*1.6 &&
                      Math.abs(mist.mean/pane.mean-1)<.55)) throw new AssertionError("pool energy");
                if(!(pane.cv<.2 && dim.cv<.2)) throw new AssertionError("window variance");
                // At a collision next to the luminous floor a terminal light-only
                // estimate has an unbounded inverse-square tail. Exercise both
                // tracking methods behind glass with a short scattering budget.
                for(boolean height:new boolean[]{false,true}) {
                    Stats dense=measure(true,height,16,flags,.095f,2);
                    if(!(dense.mean>1.50 && dense.mean<2.1 && dense.cv<3.1 && dense.peak<650))
                        throw new AssertionError("terminal phase MIS "+dense);
                }
                System.out.println("PASS window, reflective pool and finite air segments");
            }
        } finally { NativeBridge.close(); }
    }
}
