import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * An opaque awning blocks the real sun. Its light can only reach the submerged
 * floor after one specular reflection from a vertical glass interface.
 * Compare against the same floor under the image source without the glass.
 * Keep the exact finite source in both walks. The analytic check uses its centre.
 */
public final class ReflectedSunTest {
    static final int W=48,H=30,N=W*H;
    static final int SAMPLES=Integer.getInteger("samples",512),RUNS=Integer.getInteger("runs",8);
    static final double X=.49153456, Y=.8708581;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static final ByteBuffer film=buffer(N*16);
    static void quad(ByteBuffer b,float x0,float x1,float y0,float y1,int material) {
        for(int i=0;i<4;i++)
            b.putFloat(i<2?x0:x1).putFloat(i<2?y0:y1).putFloat(i==0||i==3?-16:16)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(material);
    }
    static double fresnel(double c) {
        double n=1.51852, ct=Math.sqrt(1-(1-c*c)/(n*n));
        double s=(c-n*ct)/(c+n*ct),p=(n*c-ct)/(n*c+ct);
        return (s*s+p*p)*.5;
    }
    static double render(int mode,int trial) throws Exception {
        var q=buffer(400);
        quad(q,-16,16,0,0,0);
        quad(q,-16,16,2,2,3);
        if(mode!=0) quad(q,.25f,16,2.75f,2.75f,5|(1<<18)); // zero-emission black stop
        if(mode==2) quad(q,-3,-3,9,3,1);
        NativeBridge.offlineSection(0,0,0,q.flip(),q.remaining()/100);
        float[] c=new float[32];
        c[1]=1; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.04f; c[13]=(float)W/H; c[14]=(float)(mode==0?-X:X); c[15]=(float)Y;
        c[17]=1; c[18]=-1; c[19]=1; c[23]=64;
        c=GraphicsProgram.compile("spectralgi 1\nsky=0\n").apply(c);
        // Only a single diffuse bounce. Disable dispersion to isolate the Fresnel coefficient.
        float[] settings={2,3,1,1,0,8,0,0,0,0,0,64,8,0,0,.5f,0,2197+67*trial,0,.05f,.75f,.3f,0,3,0,0,0};
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        for(int i=0;i<SAMPLES;i+=16) NativeBridge.offlineRender(Math.min(16,SAMPLES-i),0,0,W,H);
        NativeBridge.offlineRead(film,null,null,null,null);
        var f=film.asFloatBuffer();
        double sum=0,peak=0;
        for(int i=0;i<N;i++) {
            if(f.get(4*i+3)!=SAMPLES) throw new AssertionError("incomplete film");
            double l=(.2126*f.get(4*i)+.7152*f.get(4*i+1)+.0722*f.get(4*i+2))/SAMPLES;
            sum+=l; peak=Math.max(peak,l);
        }
        System.out.printf(Locale.ROOT,"%d mode %d Y %.7f peak %.5f%n",trial,mode,sum/N,peak);
        return sum/N;
    }
    public static void main(String[] args) throws Exception {
        if(RUNS<2 || SAMPLES<1) throw new IllegalArgumentException();
        NativeBridge.loadOffline();
        try {
            NativeBridge.offlineAtlas(1,1,buffer(4).putInt(0xffa0a0a0).flip());
            double blocked=render(1,0);
            if(!(Math.abs(blocked)<1e-6)) throw new AssertionError("direct leak "+blocked);
            double mean=0,sq=0;
            for(int i=0;i<RUNS;i++) {
                double a=render(0,i),b=render(2,i);
                if(!(a>0)) throw new AssertionError("image source missing");
                double r=b/a;
                mean+=r; sq+=r*r;
            }
            mean/=RUNS;
            double error=Math.sqrt(Math.max(0,sq/RUNS-mean*mean)/(RUNS-1)),target=fresnel(X/Math.hypot(X,Y));
            System.out.printf(Locale.ROOT,"reflected / virtual %.8f SE %.8f target %.8f%n",mean,error,target);
            if(Math.abs(mean-target)>.0025+4*error || error>.004 || !Double.isFinite(mean))
                throw new AssertionError("reflected solar energy or variance");
            System.out.println("PASS reflected sun");
        } finally {NativeBridge.offlineClose();}
    }
}
