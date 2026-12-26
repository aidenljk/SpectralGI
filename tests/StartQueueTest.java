import dev.spectralgi.NativeBridge;
import java.nio.*;
import java.util.Locale;

/** A cut to a full frame of dispersive glass needs four starts per pixel immediately.
 *  The initial queue budget is only 2.5. Every pixel must still receive a sample. */
public final class StartQueueTest {
    static final int W=256,H=128,N=W*H;
    static ByteBuffer bytes(int n){return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    static void plate(ByteBuffer b,float y,int m) {
        // A parallel back plate activates the analytic slab path and would
        // test only two starts. The tilted lamp forces the prism split.
        for(int i=0;i<4;i++) b.putFloat(i<2?-32:32).putFloat(y+(m==1?0:i<2?-2:2)).putFloat(i==0||i==3?-32:32)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(m);
    }
    static double[] read(float[] c,int flags) {
        NativeBridge.render(0,W,H,c,flags,6,0);
        ByteBuffer film=bytes(N*16);
        NativeBridge.readLinear(film);
        int dark=0;
        double[] rgb=new double[3];
        for(int i=0;i<N;i++) {
            double sum=0;
            for(int k=0;k<3;k++) {
                float v=film.getFloat(16*i+4*k);
                if(!Float.isFinite(v)) throw new AssertionError("NaN in queue");
                rgb[k]+=v/N;
                sum+=v;
            }
            if(!(sum>.0001)) dark++;
        }
        System.out.printf(Locale.ROOT,"flags=%d empty=%d/%d means %.6f %.6f %.6f%n",flags,dark,N,rgb[0],rgb[1],rgb[2]);
        if(dark!=0) throw new AssertionError("Unshaded pixels "+dark);
        return rgb;
    }
    public static void main(String[] args) {
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
            ByteBuffer q=bytes(200);
            plate(q,0,1); plate(q,-3.f,5|24<<8);
            NativeBridge.section(0,0,0,q.flip(),2);
            float[] c=new float[32];
            c[1]=1;c[4]=-1;c[6]=1;c[11]=1;c[12]=.35f;c[13]=2;
            c[14]=1;c[15]=.1f;c[17]=1;c[18]=-1;c[23]=96;
            double[] first=read(c,5),last=null;
            for(int j=0;j<5;j++)last=read(c,5);
            for(int j=0;j<3;j++)if(Math.abs(first[j]/last[j]-1)>.035)
                throw new AssertionError("First frame energy");
            System.out.println("PASS first-frame coverage and radiance");
        } finally {NativeBridge.close();}
    }
}
