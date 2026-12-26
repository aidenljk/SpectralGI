import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A clear parallel window inside a uniform dome. Reflection and transmission
 * return the same constant. Metering must see the illumination behind the
 * glass, even though compositing and motion need the near interface. */
public final class OpticalMeterTest {
    static final int W=960, H=540;
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    record Reading(float exposure,double light) {}

    static Reading take(boolean glass,int flags) {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
        NativeBridge.look(0,0);
        if(glass) {
            var q=bytes(200);
            for(int side=0;side<2;++side) {
                for(int v=0;v<4;++v) {
                    int k=side==0?v:3-v;
                    q.putFloat(k<2?-16:16).putFloat(k==1||k==2?16:-16).putFloat(2+side*.125f);
                    q.putFloat(.5f).putFloat(.5f).putInt(-1);
                }
                q.putInt(1);
            }
            NativeBridge.section(0,0,0,q.flip(),2);
        }
        float[] c=new float[32];
        c[5]=c[10]=c[29]=1;
        c[6]=c[15]=c[18]=-1;
        c[12]=.35f; c[13]=(float)W/H; c[23]=80;
        c=GraphicsProgram.compile("""
            spectralgi 1
            key = 0
            sky = .22
            """).apply(Environment.from(c).sky(true,2.2f).snapshot());
        int[] size=NativeBridge.dlss(W,H,3);
        if(size==null) throw new AssertionError(NativeBridge.dlssStatus());
        for(int i=0;i<48;++i) NativeBridge.render(0,size[0],size[1],c,flags,4,0);
        if(!NativeBridge.dlssActive()) throw new AssertionError(NativeBridge.dlssStatus());
        var out=bytes(12*W*H);
        NativeBridge.readReconstructed(out,W,H);
        double sum=0;
        for(int p=0;p<W*H;p++) sum+=out.getFloat(12*p+4);
        return new Reading(NativeBridge.exposure(),sum/(W*H));
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            int failures=0;
            for(int flags:new int[]{9,1033}) {
                var a=take(false,flags);
                var b=take(true,flags);
                double ev=Math.log(b.exposure/a.exposure)/Math.log(2);
                System.out.printf(Locale.ROOT,"flags %d open %.6f glass %.6f EV %+.6f green %.6f -> %.6f%n",
                        flags,a.exposure,b.exposure,ev,a.light,b.light);
                if(!(a.light>.1 && a.light<.4 && Math.abs(b.light/a.light-1)<.1 && Math.abs(ev)<.25)) failures++;
            }
            if(failures!=0) throw new AssertionError("window changed uniform sky exposure in "+failures+" modes");
            System.out.println("PASS metering through glass with a uniform dome");
        } finally { NativeBridge.close(); }
    }
}
