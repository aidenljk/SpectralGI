import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.*;
import java.util.*;

/** Exercise the PNG path, the ordinary, graded and fallback GPU displays against
 * exactly the same bright source. The display response must not enter the film. */
public final class FilmResponseTest {
    static final int W=48,H=32,N=W*H;
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    static int encode(float v) {
        double x=(v*(2.51*v+.03))/(v*(2.43*v+.59)+.14);
        return (int)Math.round(255*Math.min(1,(x<.0031308?12.92*x:1.055*Math.pow(x,1/2.4)-.055)));
    }
    static float[] frame(float strength) {
        float[] c=new float[32];
        c[1]=64; c[5]=1; c[6]=1; c[10]=1; c[12]=.6f; c[13]=(float)W/H;
        c[15]=1; c[17]=1; c[23]=100; c[27]=1;
        return Environment.from(c).highlights(strength).snapshot();
    }
    static void sweep() {
        final int n=2048;
        float[] light=new float[3*n], out=light.clone(), original;
        for(int i=0;i<n;i++) {
            float p=(float)Math.pow(2,-8.+24.*i/(n-1));
            light[3*i]=p; light[3*i+1]=.25f*p; light[3*i+2]=.03125f*p;
        }
        original=light.clone();
        for(float strength:new float[]{0,.00001f,.25f,.5f,1}) {
            NativeBridge.developImage(light,n,1,1,0,0,out,frame(strength));
            for(int i=0;i<n;i++) {
                float x=out[i*3],peak=light[i*3];
                check(Float.isFinite(x) && (i==0 || x>out[i*3-3]),"non-monotonic shoulder "+i);
                check(x<=peak*1.00001,"amplification");
                check(Math.abs(out[i*3+1]/x-.25)<1.e-6 && Math.abs(out[i*3+2]/x-.03125)<1.e-6,"hue");
                if(peak<=1 || strength==0) check(x==peak,"diffuse changed");
            }
        }
        check(out[3*n-3]<5,"unbounded");
        check(Arrays.equals(original,light),"modified film");
        light=new float[3*N]; Arrays.fill(light,.025f);
        int center=3*(H/2*W+W/2);
        Arrays.fill(light,center,center+3,400.f);
        var raw=light.clone();
        NativeBridge.lookImage(light,W,H,1,.35f,0,raw);
        NativeBridge.developImage(light,W,H,1,.35f,0,out,frame(1));
        double halo=(out[center+6]-.025)/(raw[center+6]-.025);
        check(halo>0 && halo<.5,"halo "+halo);
        System.out.printf(Locale.ROOT,"halo ratio %.5f%n",halo);
        boolean rejected=false;
        try { NativeBridge.developImage(light,Integer.MAX_VALUE,Integer.MAX_VALUE,1,1,1,out,frame(1)); }
        catch(IllegalArgumentException expected) { rejected=true; }
        check(rejected,"overflow");
    }
    static void signed() throws ReflectiveOperationException {
        var display=Class.forName("dev.spectralgi.RenderQueue").getDeclaredMethod("displayLinear",
                float[].class,int.class,int.class,float.class,boolean.class,float[].class);
        display.setAccessible(true);
        float[] film={-.02f,.33f,.51f, -.15f,.33f,.51f, -.5f,.33f,.51f};
        float[] original=film.clone(), plain=frame(1);
        var camera=Environment.from(plain).perceptualDisplay(true).snapshot();
        var identity=GraphicsProgram.compile("spectralgi 1\npost=value").apply(camera);
        check(!Environment.hasPerceptualDisplay(plain) && Environment.hasPerceptualDisplay(identity),"camera opt in");
        check(Arrays.equals(plain,Environment.from(camera).perceptualDisplay(false).snapshot()),"camera opt out");
        for(boolean look:new boolean[]{true,false}) {
            float[] normal=(float[])display.invoke(null,film,3,1,1f,look,camera);
            float[] pack=(float[])display.invoke(null,film,3,1,1f,look,identity);
            for(int i=0;i<film.length;i++)
                check(Float.isFinite(normal[i]) && normal[i]>=0 && Math.abs(normal[i]-pack[i])<1e-5,
                    "post=value clipped signed film at "+i);
            check(normal[0]>normal[3] && normal[3]>normal[6],"cyan saturation was clipped");
            check(Arrays.equals(original,film),"modified original");
        }
        float[] extreme={Float.NaN, Float.POSITIVE_INFINITY,1, -20,0,0, 10000,2,2};
        NativeBridge.developImage(extreme,3,1,1,0,0,extreme,camera);
        for(float v:extreme) check(Float.isFinite(v) && v>=0 && v<7.25f,"unbounded display");
    }
    static void match(boolean graded,boolean perceptual) {
        var pack=GraphicsProgram.compile("spectralgi 1\nsky=vec3(120,36,6)\nkey=0"+(graded?"\npost=value.bgr*.3":""));
        float[] c=pack.apply(Environment.from(frame(1)).perceptualDisplay(perceptual).snapshot());
        float[] source={120,36,6}, response=new float[3];
        for(int flags:new int[]{1,9,33}) {
            // readLinear on the OptiX denoiser path reads its bounded half-precision
            // input. The three channels must have one common scale, never clip separately.
            float[] input=source.clone();
            if(flags==9) for(int j=0;j<3;j++) input[j]*=64f/120;
            NativeBridge.developImage(input,1,1,1,0,0,response,c);
            NativeBridge.render(0,W,H,c,flags,4,0);
            var data=bytes(4*N); NativeBridge.readback(data);
            var linear=bytes(16*N); NativeBridge.readLinear(linear);
            int i=(H/2)*W+W/2;
            int rgba=data.getInt(4*i);
            System.out.printf(Locale.ROOT,"flags %d grade %s perceptual %s raw %.4f %.4f %.4f display #%08X%n",
                flags,graded,perceptual,linear.getFloat(16*i),linear.getFloat(16*i+4),linear.getFloat(16*i+8),rgba);
            for(int j=0;j<3;j++) {
                int level=rgba>>(j*8)&255;
                int expected=encode(response[j]);
                check(Math.abs(level-expected)<=2,"develop "+flags+" channel "+j+" got "+level+" expected "+expected);
                check(Math.abs(linear.getFloat(16*i+j*4)-input[j])<.08,"raw changed "+flags);
            }
        }
    }
    public static void main(String[] args) throws ReflectiveOperationException {
        NativeBridge.load();
        try {
            NativeBridge.reset(); NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
            NativeBridge.look(0,0);
            sweep();
            signed();
            for(boolean perceptual:new boolean[]{false,true}) {
                match(false,perceptual);
                match(true,perceptual);
            }
            System.out.println("PASS highlight response");
        } finally { NativeBridge.close(); }
    }
}
