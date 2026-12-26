import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.GraphicsProgram;
import java.util.List;
import java.util.Locale;
import static java.lang.Math.*;

/** Conservative bubbles inside a constant dome, then a side lamp
 * in a black tank. All rays start in liquid. */
public final class BubbleLightingTest {
    static final int W=64,H=48,N=W*H;
    static final FogVolume CLOUD=new FogVolume(0,1,0,1,1,1,1.8f);
    static final GraphicsProgram CLEAR=GraphicsProgram.compile("spectralgi 1\nwater = value * 0\n");

    static void dome() {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,TerminalSegmentTest.buffer(4).putInt(0,-1));
        NativeBridge.offlineHdri(1,1,new float[]{1,1,1});
        // Escaping liquid ends at the geometry sphere. Bracket the cloud
        // and camera with two markers of negligible solid angle.
        var q=TerminalSegmentTest.buffer(200);
        TerminalSegmentTest.plane(q,-128,.001f,true,0);
        TerminalSegmentTest.plane(q,128,.001f,false,0);
        NativeBridge.offlineSection(0,0,0,q.flip(),2);
    }

    static void sideLamp() {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,TerminalSegmentTest.buffer(4).putInt(0,-1));
        NativeBridge.offlineHdri(1,1,new float[3]);
        var q=TerminalSegmentTest.buffer(200);
        WaterLampTest.sheet(q,2.1f,0,.92f,TerminalSegmentTest.WHITE_LAMP,true,true);
        // A black emission-only substrate.
        WaterLampTest.sheet(q,0,-.1f,10,WaterLampTest.UNIFORM,true,true);
        NativeBridge.offlineSection(0,0,0,q.flip(),2);
    }
    static float[] camera(boolean cloud) {
        float[] c=new float[32];
        c[1]=2; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.1f; c[13]=(float)W/H;
        c[15]=-1; c[17]=1; c[18]=-1; c[19]=1; c[23]=100; c[27]=1;
        c[29]=1/.97f; // Normalize the daylight HDRI gain, including the bare tank.
        var frame=Environment.from(c).naturalWater(true);
        if(cloud) frame.bubbles(new BubbleField(0,0,List.of(CLOUD)));
        return CLEAR.apply(frame.snapshot());
    }

    static double render(String name,boolean cloud,int diagnostic,boolean strict,int mode,int samples) {
        float[] config={1,4,1,1,0,0,0,0,1,strict?1:0,0,0,1,0,.012f,.5f,diagnostic,119,
                        mode,.05f,.75f,.3f,0,3,0,0};
        NativeBridge.offlineBegin(W,H,config,camera(cloud),null,true);
        int step=mode<2?8:1;
        for(int i=0;i<samples;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
        var data=TerminalSegmentTest.buffer(16*N);
        NativeBridge.offlineRead(data,null,null,null,null);
        double sum=0,peak=0;
        for(int i=0;i<N;i++) {
            float n=data.getFloat(i*16+12);
            if(!(n>0)) throw new AssertionError("missing samples "+n);
            double green=data.getFloat(i*16+4)/n;
            sum+=green;
            peak=max(peak,green);
        }
        System.out.printf(Locale.ROOT,"%-22s green %.8f peak %.5g%n",name,sum/N,peak);
        return sum/N;
    }

    static void check(double ratio,double bound,String name) {
        if(!(abs(ratio-1)<bound)) throw new AssertionError(name+" ratio "+ratio);
    }

    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            dome();
            double bare=render("dome",false,0,true,0,64);
            if(!(bare>.1 && Double.isFinite(bare))) throw new AssertionError("unlit reference dome");
            double glow=render("multiple scattering",true,0,true,0,128);
            check(glow/bare,.012,"white furnace");
            double one=render("only one collision",true,0,false,0,128);
            // Independent angular and chord quadrature in native/bubble_transport.cpp
            // gives .47025 at 550 nm, within .0015 across all tabulated wavelengths.
            check(one/(bare*.47025),.016,"terminal path");
            sideLamp();
            double phase=render("phase alone",true,-1,false,0,512);
            double light=render("lamp alone",true,-2,false,0,192);
            double mis=render("competing estimates",true,0,false,0,192);
            check(phase/mis,.045,"phase");
            check(light/mis,.028,"lamp");
            if(Boolean.getBoolean("all")) {
                double pt=render("PT",true,0,true,0,256);
                for(int i:new int[]{2,3,7}) check(render("integrator "+i,true,0,true,i,192)/pt,.06,"mode "+i);
            }
            System.out.println("PASS conservative bubbles, finite depth and lamp sampling");
        } finally {
            NativeBridge.offlineClose();
        }
    }
}
