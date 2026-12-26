import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A sun-lit pool with a diffuse floor. Forward scattering can interrupt a
 * high-density solar sample just as path roulette starts. Check the raw
 * second moment as well as the mean so rare, huge weights stay visible. */
public final class WaterRouletteTest {
    static final int W=128,H=72,N=W*H;
    static final int FRAMES=Integer.getInteger("frames",384);
    static final int SPP=Integer.getInteger("spp",64);
    static final int RUNS=Integer.getInteger("runs",12);
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static final ByteBuffer PIXELS=bytes(16*N);

    static void face(ByteBuffer m,float y,int material,boolean reverse) {
        for(int i=0;i<4;i++) {
            int x=i<2?-40:40,z=i==0||i==3?-40:40;
            m.putFloat(reverse?z:x).putFloat(y).putFloat(reverse?x:z)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        m.putInt(material);
    }
    static float[] scene() {
        NativeBridge.reset();
        NativeBridge.offlineReset();
        var atlas=bytes(4).putInt(0,-1);
        NativeBridge.atlas(1,1,atlas);
        NativeBridge.offlineAtlas(1,1,atlas);
        var q=bytes(300);
        face(q,0,0,false); face(q,6,3,false); face(q,6,3,true);
        NativeBridge.section(0,0,0,q.flip(),3);
        NativeBridge.offlineSection(0,0,0,q.rewind(),3);
        float[] c=new float[32];
        c[1]=4.75f; c[4]=-.8f; c[5]=.6f; c[6]=-1; c[10]=.6f; c[11]=.8f;
        c[12]=.34f; c[13]=(float)W/H; c[14]=.6f; c[15]=.8f; c[17]=1;
        c[18]=-1; c[19]=1; c[23]=160; c[27]=1;
        return Environment.from(c).naturalWater(true).snapshot();
    }

    static final class Stats {
        double sum,sq,peak;
        long count;
        void pass(boolean live,int expected) {
            var f=PIXELS.asFloatBuffer();
            for(int i=0;i<N;i++) {
                double samples=live?1:f.get(i*4+3);
                if(samples!=expected) throw new AssertionError("partial film");
                double y=(.2126*f.get(i*4)+.7152*f.get(i*4+1)+.0722*f.get(i*4+2))/samples;
                sum+=y; sq+=y*y; count++;
                peak=Math.max(peak,y);
            }
        }
        double result(String name, double maxRelativeVariance) {
            double avg=sum/count, m2=sq/count;
            System.out.printf(Locale.ROOT,"%s n=%d Y=%.8f E2=%.7f cv2=%.6g max=%.6g%n",
                    name,count,avg,m2,m2/(avg*avg)-1,peak);
            if(!(avg>.5 && m2/(avg*avg)-1 < maxRelativeVariance))
                throw new AssertionError("Solar variance at " + name);
            return avg;
        }
    }

    static double live(float[] c,int flags) {
        Stats stats=new Stats();
        for(int i=0;i<FRAMES;i++) {
            NativeBridge.renderAt(0,W,H,c,NativeBridge.SPECTRAL_WALK|5|flags,12,0,3);
            NativeBridge.readLinear(PIXELS);
            stats.pass(true,1);
        }
        return stats.result("live-"+flags,12.);
    }

    static double offline(float[] c,int depth,int runs) {
        Stats stats=new Stats();
        float[] settings={0,depth,1,1,0,8,1,1,1,1,0,0,1,0,.012f,.5f,0,19,0,.05f,.75f,.3f,0,3,0};
        for(int i=0;i<runs;i++) {
            settings[17]=7549*(1+i)+97;
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            for(int x=0;x<SPP;x+=16) NativeBridge.offlineRender(Math.min(16,SPP-x),0,0,W,H);
            NativeBridge.offlineRead(PIXELS,null,null,null,null);
            stats.pass(false,SPP);
        }
        return stats.result("offline-"+depth,.18);
    }

    public static void main(String[] args) {
        if(!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE"))) throw new IllegalArgumentException("raw samples required");
        NativeBridge.load();
        try {
            float[] c=scene();
            double live=live(c,0);
            double balanced=live(c,NativeBridge.SPECTRAL_BALANCED);
            double fast=live(c,NativeBridge.SPECTRAL_FAST);
            double early=offline(c,2,RUNS), normal=offline(c,3,RUNS), late=offline(c,8,RUNS);
            for(double value:new double[]{live,balanced,fast,early,normal}) {
                if(!(Math.abs(value/late-1)<.012)) throw new AssertionError("Mean changed with roulette");
            }
            System.out.println("PASS guided solar roulette in scattering water");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
