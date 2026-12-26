import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Finite emitters across a plane. Uses raw samples to exclude temporal
 * filters. Run with SPECTRALGI_READ_SAMPLE=1. All means are linear. */
public final class WaterLampTest {
    static final int W=72,H=42,N=W*H,UNIFORM=5|1<<18;
    static final boolean REPORT=Boolean.getBoolean("reportOnly");
    static ByteBuffer mem(int n) {return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    static final ByteBuffer pixels=mem(16*N);
    static void sheet(ByteBuffer mesh,float x,float y,float size,int m,boolean up,boolean wet) {
        for(int i=0;i<4;i++) {
            float u=i>=2?size:-size,v=i==0||i==3?-size:size;
            mesh.putFloat(x+(up?u:v)).putFloat(y).putFloat(up?v:u)
                .putFloat(.5f).putFloat(.5f).putInt(0xffffff|(wet && i==0?3<<24:0));
        }
        mesh.putInt(m);
    }
    static double measure(boolean below,int flags,int bounces,int frames,boolean tiny,boolean blocked) {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,mem(4).putInt(0,0xffb0b0b0));
        ByteBuffer mesh=mem(400);
        sheet(mesh,0,below?0:5,14,0,below,false);
        sheet(mesh,0,2,14,3,true,false);
        sheet(mesh,tiny?5:3,below?5:0,tiny?.12f:1.5f,UNIFORM|(tiny?1200:20)<<19,!below,!below);
        if(blocked) {
            // In the water leg a flat connector reaches x ~1.24. The
            // unrefracted chord passes x=1.90. The baffle covers only the
            // refracted path, and has an absorbing emission-only surface.
            sheet(mesh,1.25f,1.90f,.35f,UNIFORM,false,false);
        }
        NativeBridge.section(0,0,0,mesh.flip(),blocked?4:3);
        float[] c=new float[32];
        c[1]=below?.04f:4.96f; c[4]=below?-1:1; c[6]=1; c[11]=c[4];
        c[12]=.03f; c[13]=(float)W/H; c[15]=-1; c[18]=-1; c[19]=below?1:0; c[23]=32; c[27]=1;
        c=Environment.from(c).waves(true,0).snapshot();
        double m=0,q=0;
        for(int i=0;i<frames;i++) {
            NativeBridge.render(0,W,H,c,flags,bounces,0);
            NativeBridge.readLinear(pixels);
            for(int j=0;j<N;j++) {
                float v=pixels.getFloat(16*j+4);
                m+=v;
                q+=(double)v*v;
            }
        }
        m/=N*frames;
        double rms=Math.sqrt(Math.max(0,q/(N*frames)-m*m));
        System.out.printf(Locale.ROOT,"receiver %s flags %3d depth %d tiny %b blocked %b green %.7f rms %.7f%n",
                below?"wet":"dry",flags,bounces,tiny,blocked,m,rms);
        return m;
    }
    static void require(boolean condition,String message) {
        if(!REPORT && !condition) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        if(!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalStateException("Set SPECTRALGI_READ_SAMPLE=1 for raw samples");
        NativeBridge.load();
        try {
            for(boolean wet:new boolean[]{true,false}) {
                double reference=measure(wet,37,8,768,false,false);
                require(reference>.02,"reference missing");
                for(int f:new int[]{5,261}) {
                    double value=measure(wet,f,8,384,false,false);
                    require(Math.abs(value/reference-1)<.045,"biased water lamp connection");
                }
            }
            for(int f:new int[]{5,261}) {
                double clear=measure(true,f,1,112,true,false);
                double dark=measure(true,f,1,112,true,true);
                require(clear>.01 && dark<clear*.035,"bent shadow lost or crossed blocker");
            }
            if(!REPORT) System.out.println("PASS finite emitter refraction, MIS, ReSTIR and bent visibility");
        } finally { NativeBridge.close(); }
    }
}
