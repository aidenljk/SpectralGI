import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A uniform emissive plane must expose the last pixels as well as the
 * interior. The film moves in both directions, including past the original
 * film border. All-large-step MLT keeps the variance of this probe small. */
public final class FilmEdgeTest {
    static final int W=32, H=24;
    static ByteBuffer buffer(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }

    static void wall() {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,buffer(4).putInt(0,-1));
        var q=buffer(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?0:16).putFloat(i==0||i==3?0:16)
                .putFloat(10).putFloat(.5f).putFloat(.5f).putInt(-1);
        NativeBridge.offlineSection(0,0,0,q.putInt(5|(1<<18)|(1<<19)).flip(),1);
    }

    static double measure(float radius,float dx,float dy,int mode) {
        float[] c=new float[32];
        c[0]=8; c[1]=8; c[2]=5; c[5]=1; c[6]=-1; c[10]=1;
        c[12]=.45f; c[13]=(float)W/H; c[18]=-1; c[23]=64; c[27]=1;
        float[] cfg={0,3,1,1,0,8,1,0,0,1,0,0,1,0,.012f,radius,0,719,mode,.05f,.75f,1,0,0,0,0};
        NativeBridge.offlineFilm(dx,dy,false);
        NativeBridge.offlineBegin(W,H,cfg,c,null,true);
        for(int i=0;i<24;i++) NativeBridge.offlineRender(mode==0?16:1,0,0,W,H);
        var p=buffer(W*H*16);
        NativeBridge.offlineRead(p,null,null,null,null);
        double[] region=new double[5];
        int[] count=new int[5];
        for(int y=0;y<H;y++) for(int x=0;x<W;x++) {
            int j=16*(y*W+x);
            double v=(.2126*p.getFloat(j)+.7152*p.getFloat(j+4)+.0722*p.getFloat(j+8))/p.getFloat(j+12);
            if(!Double.isFinite(v)) throw new AssertionError("Invalid pixel");
            int k=x==0?0:x==W-1?1:y==0?2:y==H-1?3:4;
            region[k]+=v;
            count[k]++;
        }
        double mean=region[4]/count[4],error=0;
        if(!(mean>.5 && mean<1.5)) throw new AssertionError("Interior "+mean);
        for(int k=0;k<4;k++) {
            region[k]/=count[k]*mean;
            error=Math.max(error,Math.abs(region[k]-1));
        }
        System.out.printf(Locale.ROOT,"mode %d radius %.2f jitter (%+.2f,%+.2f) interior %.5f L/R/B/T %.6f %.6f %.6f %.6f%n",
                mode,radius,dx,dy,mean,region[0],region[1],region[2],region[3]);
        return error;
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            wall();
            double worst=measure(.5f,.4375f,-.375f,0);
            for(float sign:new float[]{-1,1}) {
                worst=Math.max(worst,measure(.5f,.4375f*sign,-.375f*sign,6));
                worst=Math.max(worst,measure(1.25f,sign,-sign,6));
            }
            if(!(worst<.025)) throw new AssertionError("Edge error "+worst);
            System.out.printf(Locale.ROOT,"PASS film edges, worst %.6f%n",worst);
        } finally {
            NativeBridge.offlineFilm(0,0,false);
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
