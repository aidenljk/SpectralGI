import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import java.util.List;
import java.util.Locale;

/** Side illumination underwater. Keep reconstruction and any history
 * out of the energy comparison. Run with SPECTRALGI_READ_SAMPLE=1. */
public final class BubbleLiveTest {
    static final int W=72,H=48;
    static double mean(boolean enabled,int flags,int frames) {
        float[] c=new float[32];
        c[1]=2; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.1f; c[13]=(float)W/H; c[15]=-1; c[18]=-1;
        c[19]=1; c[23]=32; c[27]=1;
        var e=Environment.from(c).naturalWater(true);
        if(enabled) e.bubbles(new BubbleField(0,0,List.of(BubbleLightingTest.CLOUD)));
        c=e.snapshot();
        var data=WaterLampTest.mem(W*H*16);
        double sum=0,sq=0;
        for(int i=0;i<frames;i++) {
            NativeBridge.render(0,W,H,c,flags,8,0);
            NativeBridge.readLinear(data);
            for(int p=0;p<W*H;p++) {
                float g=data.getFloat(16*p+4);
                sum+=g;
                sq+=(double)g*g;
            }
        }
        double n=(double)W*H*frames,m=sum/n;
        System.out.printf(Locale.ROOT,"cloud %b flags %d green %.7g SE %.4g%n",enabled,flags,m,
                Math.sqrt(Math.max(0,sq/n-m*m)/n));
        if(!(m>=0 && Double.isFinite(m))) throw new AssertionError("invalid film");
        return m;
    }
    public static void main(String[] args) {
        if(!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE"))) throw new AssertionError("raw samples required");
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,WaterLampTest.mem(4).putInt(0,-1));
            var q=WaterLampTest.mem(400);
            WaterLampTest.sheet(q,2.1f,0,.92f,TerminalSegmentTest.WHITE_LAMP,true,true);
            WaterLampTest.sheet(q,0,-.1f,64,WaterLampTest.UNIFORM,true,true);
            WaterLampTest.sheet(q,0,3,64,WaterLampTest.UNIFORM,false,true);
            NativeBridge.section(0,0,0,q.flip(),3);
            for(int flags:new int[]{37,1061}) {
                double none=mean(false,flags,192);
                double on=mean(true,flags,512);
                double phase=mean(true,flags|64,1024);
                if(!(on>none*2 && on>1.e-4)) throw new AssertionError("missing side illumination");
                if(!(Math.abs(on/phase-1)<.055)) throw new AssertionError("direct lighting vs phase");
            }
            System.out.println("PASS raw RGB and wavelength-packet bubble lighting");
        } finally {
            NativeBridge.close();
        }
    }
}
