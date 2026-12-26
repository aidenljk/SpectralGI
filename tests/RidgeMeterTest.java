import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** Bring the same neutral, sunlit hillside across 1000 blocks of
 * first-hit view depth. Exposure must still see a surface. */
public final class RidgeMeterTest {
    static final int W=640, H=360;
    static ByteBuffer bytes(int size) {
        return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
    }
    record Reading(double exposure,double green) {}
    static Reading take(int range,int color) throws Exception {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
        ByteBuffer q=bytes(100);
        for(int i=0;i<4;i++) {
            q.putFloat(range).putFloat(i<2?-280:280).putFloat(i==1 || i==2?480:-480)
                    .putFloat(.5f).putFloat(.5f).putInt(color);
        }
        NativeBridge.section(0,0,0,q.putInt(8).flip(),1);
        float[] c=new float[32];
        c[3]=1; c[8]=1; c[10]=1; c[12]=.11f; c[13]=(float)W/H; c[15]=1;
        c[18]=-1; c[23]=192;
        float[] r=new float[24];
        // Keep even the furthest corner before the intentional streaming fade at 82%.
        Arrays.fill(r,1920);
        c=Environment.from(c).sun(-.8f,.6f,0,1,0).sky(true,2.2f)
                .landscape(r).aerialPerspective(false).snapshot();
        int flags=9;
        long start=System.nanoTime();
        while(!NativeBridge.prepareLive(flags,GraphicsProgram.EMPTY,true)) {
            if(System.nanoTime()-start>300_000_000_000L) throw new AssertionError("Live pipeline timeout");
            Thread.sleep(8);
        }
        int[] size=NativeBridge.dlss(W,H,2);
        if(size==null)throw new AssertionError(NativeBridge.dlssStatus());
        for(int i=0;i<48;i++) NativeBridge.render(0,size[0],size[1],c,flags,3,0);
        if(!NativeBridge.dlssActive())throw new AssertionError(NativeBridge.dlssStatus());
        var out=bytes(12*W*H);
        NativeBridge.readReconstructed(out,W,H);
        double sum=0;
        for(int i=0;i<W*H;i++) sum+=out.getFloat(12*i+4);
        Reading got=new Reading(NativeBridge.exposure(),sum/(W*H));
        System.out.printf(Locale.ROOT,"%d %08x exposure %.6g green %.6g%n",range,color,got.exposure,got.green);
        return got;
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            int bad=0;
            for(int color:new int[]{0xff888888,0xffeeeeee}) {
                var near=take(952,color);
                for(int d:new int[]{1024,1456}) {
                    var far=take(d,color);
                    double ev=Math.log(far.exposure/near.exposure)/Math.log(2);
                    System.out.printf(Locale.ROOT,"EV %+.6f%n",ev);
                    if(!(near.green>.001 && Math.abs(ev)<.20 && Math.abs(far.green/near.green-1)<.05))bad++;
                }
            }
            if(bad!=0)throw new AssertionError("distant meter mismatches "+bad);
            System.out.println("PASS distant terrain exposure");
        } finally {NativeBridge.close();}
    }
}