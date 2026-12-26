import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Locale;

/** The roof shadows a short plume. Only the reflection in a flat pool
 * has a direct path to the sun. Use the measured disk radiance and an
 * independent, first-order solution in an optically thin plume. */
public final class MistMirrorTest {
    static final int W=160,H=90;
    static final float SY=.25f,SZ=(float)Math.sqrt(1-SY*SY);
    static final int FLAGS=1|32;
    static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    static void plane(ByteBuffer data,float y,float span,int material) {
        for(int i=0;i<4;i++)
            data.putFloat(i<2?-span:span).putFloat(y).putFloat(i==0 || i==3?-span:span)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        data.putInt(material);
    }

    static double measure(float peak,boolean direct,int frames) {
        float[] c=new float[32];
        c[2]=direct?3:-1;
        c[4]=direct?SY:0;
        c[5]=direct?SZ:1;
        c[6]=1;
        c[10]=c[5];
        c[11]=-c[4];
        c[12]=.001f;
        c[13]=(float)W/H;
        c[15]=SY; c[16]=SZ; c[17]=1;
        c[18]=-1; c[23]=96; c[27]=1;
        Environment env=Environment.from(c).wetSurfaces(true);
        if(peak>0) env.fogVolumes(List.of(new FogVolume(0,0,0,.24f,.05f,.25f,peak)));
        c=GraphicsProgram.compile("spectralgi 1\nsky=0").apply(env.snapshot());
        for(int i=0;i<frames;i++) NativeBridge.render(0,W,H,c,FLAGS,6,0);
        var film=buffer(W*H*16);
        NativeBridge.readLinear(film);
        double sum=0;
        for(int i=0;i<W*H;i++) {
            if(film.getFloat(16*i+12)!=frames) throw new AssertionError("unexpected history");
            sum+=film.getFloat(16*i+4);
        }
        return sum/(W*H);
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,buffer(4).putInt(0,0xff000000));
            var b=buffer(200);
            plane(b,.225f,1.5f,0);
            plane(b,-.30f,6,3);
            NativeBridge.section(0,0,0,b.flip(),2);
            double disk=measure(0,true,8);
            double clear=measure(0,false,8);
            double n=1.3335, t=Math.sqrt(1-(1-SY*SY)/(n*n));
            double s=(SY-n*t)/(SY+n*t),p=(n*SY-t)/(n*SY+t);
            double fresnel=.5*(s*s+p*p);
            double g=.76;
            double phase=(1-g*g)/(4*Math.PI*Math.pow(1+g*g-2*g*SZ,1.5));
            for(float peak:new float[]{.026f,.061f}) {
                double prediction=disk*(2*Math.PI*1.105e-5)*phase*fresnel*(16./15*.25*peak);
                double lit=measure(peak,false,384);
                System.out.printf(Locale.ROOT,"disk %.7g clear %.7g peak %.5f predicted %.7g measured %.7g ratio %.4f%n",
                        disk,clear,peak,prediction,lit,lit/prediction);
                if(!(disk>0 && clear==0 && Math.abs(lit/prediction-1)<.09))
                    throw new AssertionError("sun through a mirrored plume");
            }
            System.out.println("PASS shadowed plume through a flat water reflection");
        } finally { NativeBridge.close(); }
    }
}
