import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.*;
import java.util.*;

/** A warm area light, opaque cover and the same falling particles across all renders. */
public final class RainLightingTest {
    static final int W=512,H=288,N=W*H;
    static ByteBuffer mem(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void sheet(ByteBuffer b,float height,float radius,int material) {
        for(int i=0;i<4;i++) b.putFloat(i<2?-radius:radius).putFloat(height)
                .putFloat(6+(i==0||i==3?-radius:radius)).putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(material);
    }
    static float[] layer(boolean lamp,boolean blocked,int precipitation,float shutter) {
        return layer(lamp,blocked,precipitation,shutter,GraphicsProgram.EMPTY);
    }
    static float[] layer(boolean lamp,boolean blocked,int precipitation,float shutter,GraphicsProgram pack) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,mem(4).putInt(0,0xff4080ff));
        var mesh=mem(200);
        sheet(mesh,0,2,lamp?5|(24<<8):0);
        if(blocked) sheet(mesh,.25f,5,0);
        NativeBridge.offlineSection(0,0,0,mesh.flip(),blocked?2:1);
        float[] c=new float[32];
        c[1]=2; c[5]=1; c[6]=-1; c[10]=1; c[12]=.59f; c[13]=(float)W/H;
        c[15]=-1; c[18]=17; c[23]=96; c[25]=1;
        var env=Environment.from(c).weather(precipitation,0,0,1).precipitation(true,1)
                .wind(.29f,4).shutter(shutter);
        float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,0,.025f,.75f,.3f};
        NativeBridge.offlineBegin(W,H,settings,pack.apply(env.snapshot()),null,true);
        var pixels=mem(16*N);
        if(!NativeBridge.offlinePrecipitation(pixels)) throw new AssertionError("Empty layer");
        float[] out=new float[N*4]; pixels.asFloatBuffer().get(out);
        return out;
    }
    static double mass(float[] a) {
        double s=0;
        for(int i=0;i<N;i++) s-=Math.log1p(-a[i*4+3]);
        return s;
    }
    static double direct(boolean cover,int kind) {
        float[] a=layer(true,cover,kind,.0125f), b=layer(false,cover,kind,.0125f);
        // Changing the light grid changes traversal and floating-point contraction.
        // Allow one 16.16 optical-depth unit per affected pixel, and a tight bound
        // on total alpha. Replaying the same frame must still be bit-exact.
        if (!Arrays.equals(a,layer(true,cover,kind,.0125f))) throw new AssertionError("Particle replay");
        double red=0,blue=0,error=0,peak=0;
        for(int i=0;i<N;i++) {
            double diff=Math.abs(a[4*i+3]-b[4*i+3]);
            error+=diff;
            peak=Math.max(peak,diff);
            red+=a[4*i]-b[4*i]; blue+=a[4*i+2]-b[4*i+2];
        }
        if(peak>1.56e-5 || error>1e-6*mass(a)) throw new AssertionError("Light changed drop coverage "+peak+", "+error);
        if(red>.001 && !(red>blue*1.4)) throw new AssertionError("Lost light spectrum");
        return red/mass(a);
    }
    static void programs() {
        var colour=GraphicsProgram.compile("""
                spectralgi 1
                precipitation = mix(vec3(1,0,0),vec3(0,0,1),source.y)
                streak = vec3(.5,1,1)
                post = tap(uv)
                """);
        var disable=GraphicsProgram.compile("spectralgi 1\nstreak = source.y");
        for(int phase:new int[]{1,-1}) {
            float[] original=layer(false,false,phase,.0125f);
            float[] painted=layer(false,false,phase,.0125f,colour);
            float[] selected=layer(false,false,phase,.0125f,disable);
            double ratio=mass(painted)/mass(original);
            if(!(Math.abs(ratio-.5)<.002)) throw new AssertionError("Streak optical depth "+ratio);
            double tint=0;
            for(int i=0;i<N;i++) {
                int j=i*4;
                if(painted[j+1]!=0 || painted[j+(phase>0?2:0)]!=0) throw new AssertionError("Wrong weather tint");
                tint+=painted[j+(phase>0?0:2)];
            }
            if(!(tint>0)) throw new AssertionError("Colour stage has no effect");
            if(phase>0?mass(selected)!=0:!Arrays.equals(original,selected))
                throw new AssertionError("Phase selection");
            System.out.printf(Locale.ROOT,"phase %d edited optical depth %.6f, tint %.6f%n",phase,ratio,tint);
        }
    }
    static double[] signal(float[] a, float[] b) {
        double[] total=new double[3];
        for(int i=0;i<N;i++) {
            int j=i*4;
            if(a[j+3]!=b[j+3]) throw new AssertionError("Spectral processing changed optical depth");
            for(int k=0;k<3;k++) {
                if(!Float.isFinite(a[j+k]+b[j+k])) throw new AssertionError("Non-finite particle");
                total[k]+=a[j+k]-b[j+k];
            }
        }
        return total;
    }

    static void spectral(int phase) {
        // Start with a custom observer before tracing a single camera path.
        // An X-only detector has a *negative* green primary. The light
        // sits exactly at y=0. Offsetting its sample would turn it off.
        String sensor="sensor=vec3(.25,0,0)\n";
        String lamp="""
                let face=step(.9999,normal.y)*step(0,-dir.y)*step(abs(position.y),0)
                let inside=step(min(position.x,4096-position.x),2)*step(abs(position.z-6),2)
                illuminant=source.z*inside*face
                """;
        var base=GraphicsProgram.compile("spectralgi 1\n"+sensor+"illuminant=0");
        var tagged=GraphicsProgram.compile("spectralgi 1\n"+sensor+lamp+"precipitation=value");
        var flat=GraphicsProgram.compile("spectralgi 1\n"+sensor+"illuminant=source.z");
        var weighted=GraphicsProgram.compile("spectralgi 1\n"+sensor+lamp+"wavelength=.5+blackbody(4000)");
        float[] dark=layer(true,false,phase,.0125f,base);
        float[] seen=layer(true,false,phase,.0125f,tagged);
        if(!Arrays.equals(seen,layer(true,false,phase,.0125f,flat)))
            throw new AssertionError("Lamp position, normal, direction or signed colour lost");
        double[] rgb=signal(seen,dark);
        if(!(rgb[0]>.001 && rgb[1]<-.2*rgb[0] && rgb[2]>.01*rgb[0]))
            throw new AssertionError("Signed sensor "+Arrays.toString(rgb));
        double relative=signal(layer(true,false,phase,.0125f,weighted),dark)[0]/rgb[0];
        if(!(Math.abs(relative-1)<.001)) throw new AssertionError("Wavelength proposal "+relative);
        float[] blind=layer(true,false,phase,.0125f,GraphicsProgram.compile("spectralgi 1\nsensor=0"));
        for(int i=0;i<N;i++) {
            if(blind[i*4]!=0 || blind[i*4+1]!=0 || blind[i*4+2]!=0 || blind[i*4+3]!=seen[i*4+3])
                throw new AssertionError("Blind sensor or coverage");
        }
        System.out.printf(Locale.ROOT,"phase %d lamp X-only detector in RGB %.5f %.5f %.5f, proposal %.5f%n",
                phase,rgb[0],rgb[1],rgb[2],relative);
    }

    static int[] live(String program) {
        float[] c=new float[32];
        c[1]=2; c[5]=1; c[6]=-1; c[10]=1; c[12]=.59f; c[13]=(float)W/H;
        c[15]=-1; c[18]=17; c[23]=96; c[25]=1; c[27]=1; c[29]=1;
        var env=Environment.from(c).weather(1,0,0,1).precipitation(true,1).wind(.29f,4).shutter(.0125f);
        float[] packed=GraphicsProgram.compile("spectralgi 1\nsky=0\nkey=0\n"+program).apply(env.snapshot());
        NativeBridge.render(0,W,H,packed,1|NativeBridge.SPECTRAL_WALK,3,0);
        var pixels=mem(4*N);
        NativeBridge.readback(pixels);
        int[] out=new int[N]; pixels.asIntBuffer().get(out);
        return out;
    }

    static void realtime() {
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,mem(4).putInt(0,-1));
            NativeBridge.look(0,0);
            // On a black sky only the neutral floor supplies radiance.
            // Read its negative green before display conversion.
            int[] plain=live("sensor=0\nprecipitation=1");
            int[] signed=live("sensor=vec3(.25,0,0)\nprecipitation=step(.000001,-value.y)");
            int[] weighted=live("sensor=vec3(.25,0,0)\nwavelength=.5+blackbody(4000)\n"
                    +"precipitation=step(.000001,-value.y)");
            if(!Arrays.equals(signed,weighted)) throw new AssertionError("Weighted live detector");
            int[] blind=live("sensor=0\nprecipitation=step(.000001,length(value))");
            int active=0;
            for(int i=0;i<N;i++) {
                if((blind[i]&0xffffff)!=0) throw new AssertionError("Live floor bypassed observer");
                if((plain[i]&0xffffff)!=0) active++;
                if(signed[i]!=plain[i]) throw new AssertionError("Live detector or projection changed");
            }
            if(active<N/100) throw new AssertionError("Too few lit drops "+active);
            System.out.println("Live signed detector pixels "+active);
        } finally { NativeBridge.close(); }
    }

    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            for(int kind:new int[]{1,-1}) {
                spectral(kind);
                double unblocked=direct(false,kind), blocked=direct(true,kind);
                System.out.printf(Locale.ROOT,"kind %d extra red %.7f blocked %.7f%n",kind,unblocked,blocked);
                if(!(unblocked>.001 && blocked<unblocked*.001)) throw new AssertionError("Visibility or local light");
            }
            double shortShutter=mass(layer(false,false,1,.004f)), longShutter=mass(layer(false,false,1,.025f));
            System.out.printf(Locale.ROOT,"long / short optical depth %.6f%n",longShutter/shortShutter);
            if(!(Math.abs(longShutter/shortShutter-1)<.08)) throw new AssertionError("Motion bias");
            programs();
        } finally { NativeBridge.offlineClose(); }
        realtime();
        System.out.println("PASS particle lighting, shutter, spectral detector and weather stages");
    }
}
