import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** The optional display-linear glare tail follows the last active plate.
 * Older buffers keep their payload and their unused bytes, even on a
 * frame where the cloud volume occupies no space. */
public final class FarBloomTest {
    private static final int W=171,H=99,PIXELS=384*216;
    private static final int SKY=8*W*H+4*PIXELS,VOLUME=8*PIXELS,GLOW=8*192*108;
    private static final int MAX=SKY+VOLUME+GLOW;
    private static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    private static void check(boolean ok,String why) {
        if(!ok) throw new AssertionError(why);
    }
    private static float[] lens(boolean clouds,boolean capped) {
        float[] c=new float[32];
        c[1]=64; c[5]=1; c[6]=1; c[10]=1; c[12]=.6f; c[13]=(float)W/H;
        c[15]=1; c[17]=1; c[23]=capped?96:384; c[27]=1;
        float[] ranges=new float[24];
        Arrays.fill(ranges,256);
        var sky=Environment.from(c).sky(true,2.2f).landscape(ranges)
                .clouds(clouds,0,192,96,1).aerialPerspective(false);
        return GraphicsProgram.compile("spectralgi 1\nsky=vec3(120,36,6)\nkey=0").apply(sky.snapshot());
    }
    private static double[] trial(boolean clouds,boolean capped,float amount,int flags) {
        NativeBridge.look(amount,0);
        float[] c=lens(clouds,capped);
        for(int i=0;i<4;i++) NativeBridge.render(0,W,H,c,flags,3,0);
        int start=SKY+(capped && clouds?VOLUME:0);
        int end=start+(capped?GLOW:0);
        long sentinel=0x7514cc8822ee408fL;
        var old=bytes(MAX-1).putLong(start,sentinel);
        var all=bytes(MAX+8).putLong(end,sentinel);
        NativeBridge.readbackFrame(old);
        NativeBridge.readbackFrame(all);
        check(old.getLong(start)==sentinel && all.getLong(end)==sentinel,"plate guard");
        check(old.limit(start).mismatch(all.limit(start))<0,"prefix changed");
        all.clear();
        double[] sum=new double[3];
        for(int p=start;p<end;p+=8) {
            for(int ch=0;ch<3;ch++) {
                float v=Float.float16ToFloat(all.getShort(p+2*ch));
                check(v>=0 && Float.isFinite(v),"non-finite glow");
                sum[ch]+=v/(GLOW/8);
            }
            check(all.getShort(p+6)==0,"alpha");
        }
        System.out.printf(Locale.ROOT,"cloud=%b capped=%b bloom=%.2f flags=%d mean=%s%n",
                clouds,capped,amount,flags,Arrays.toString(sum));
        if(capped && amount>0 && flags==9)
            check(sum[0]>sum[1] && sum[1]>sum[2] && sum[1]>.001,"glow missing");
        else check(Arrays.equals(sum,new double[3]),"stale glow");
        return sum;
    }
    public static void main(String[] args) {
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
            trial(false,true,.35f,9);
            trial(false,true,0,9);
            trial(true,true,.35f,9);
            trial(true,true,.35f,1);
            trial(false,false,.35f,9);
            trial(true,false,.35f,9);
            System.out.println("PASS raster glow and optional plate bounds");
        } finally { NativeBridge.close(); }
    }
}