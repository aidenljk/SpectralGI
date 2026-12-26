import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Repeatable MLT bootstrap, continued mutation and film shift vs a direct path reference.
 * Use -Dpack=true for non-default proposal probabilities and spectral attenuation. */
public final class MltTest {
    static final int W=144, H=96, N=W*H;
    static final int STEPS=Integer.getInteger("steps",64);
    static final boolean PACK=Boolean.getBoolean("pack");
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void sheet(ByteBuffer b,float y,float span,boolean floor) {
        for (int i=0;i<4;i++) b.putFloat(i>=2?span:-span).putFloat(y).putFloat((i==0||i==3)==floor?-span:span)
            .putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(floor?0:5|(24<<8));
    }
    static double[] run(int mode,int seed,float shift) {
        float[] c=new float[32];
        c[1]=1.7f; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.55f; c[13]=(float)W/H;
        c[15]=1; c[18]=-1; c[23]=100;
        if(PACK) c=GraphicsProgram.compile("""
                spectralgi 1
                emission=value*.8
                bsdf=.75
                spectrum=.5
                proposal=.72
                roulette=.65
                """).apply(c);
        float[] settings={0,3,1,1,0,8,1,0,0,1,0,0,1,0,.012f,.5f,0,seed,mode,.05f,.75f,.3f,0};
        long start=System.nanoTime();
        NativeBridge.offlineFilm(shift,-.5f*shift,false);
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        long ready=System.nanoTime();
        int step=mode==0?16:1;
        double bootstrap=NativeBridge.offlineRender(step,0,0,W,H);
        long first=System.nanoTime();
        ByteBuffer film=bytes(N*16), moments=bytes(N*16);
        NativeBridge.offlineRead(film,moments,null,null,null);
        float count=film.getFloat(12);
        double gpu=0;
        for(int i=1;i<STEPS;i++) gpu+=NativeBridge.offlineRender(step,0,0,W,H);
        NativeBridge.offlineRead(film,moments,null,null,null);
        if(!(film.getFloat(12)>count && count>0)) throw new AssertionError("Chain failed to advance");
        double[] mean=new double[5]; // green and red/blue channels plus inner/outer green irradiance
        for(int i=0;i<N;i++) {
            int p=16*i;
            float w=film.getFloat(p+12);
            if(!(w>0 && moments.getFloat(p+12)>0)) throw new AssertionError("Empty film");
            for(int j=0;j<4;j++) {
                float a=film.getFloat(p+4*j), m=moments.getFloat(p+4*j);
                if(!(Float.isFinite(a) && Float.isFinite(m) && m>=0)) throw new AssertionError("Invalid moments");
                if(j<3) mean[j]+=a/w;
            }
            boolean center=Math.abs(i%W-W/2)<W/4 && Math.abs(i/W-H/2)<H/4;
            mean[center?3:4]+=film.getFloat(p+4)/w;
        }
        for(int i=0;i<mean.length;i++) mean[i]/=N;
        System.out.printf(Locale.ROOT,
            "mode %d pack %s seed %d shift %+.2f begin %.3fs first %.3fs (%.3fms GPU) %d steps %.3fms GPU %.4fms/step weight %.2f G %.7f center %.7f%n",
            mode,PACK,seed,shift,(ready-start)*1e-9,(first-ready)*1e-9,bootstrap,STEPS-1,gpu,gpu/(STEPS-1),
            film.getFloat(12),mean[1],mean[3]);
        return mean;
    }
    public static void main(String[] args) {
        if(STEPS<2) throw new IllegalArgumentException("steps must be at least 2");
        NativeBridge.loadOffline();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,0xffbcbcbc));
            var mesh=bytes(200);
            sheet(mesh,0,10,true); sheet(mesh,3,1.4f,false);
            NativeBridge.offlineSection(0,0,0,mesh.flip(),2);
            for(float shift:new float[]{0,.33f}) {
                var reference=run(0,7,shift);
                if(!(reference[1]>.05)) throw new AssertionError("Dark reference");
                for(int seed:new int[]{7,31}) {
                    var result=run(6,seed,shift);
                    for(int j=0;j<result.length;j++) {
                        double ratio=result[j]/reference[j];
                        if(!(Math.abs(1-ratio)<.05)) throw new AssertionError("Region or channel "+j+" ratio "+ratio);
                    }
                }
            }
            System.out.println("PASS MLT");
        } finally { NativeBridge.offlineClose(); }
    }
}
