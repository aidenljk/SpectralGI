import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.*;
import java.util.*;

/** A featureless plane, a black sky and a sun. Tests positional cloud attenuation
 * and co-moving receivers independently of environment and exposure changes. */
public final class CloudShadowTest {
    static final int W=112,H=72,N=W*H;
    static final GraphicsProgram DARK=GraphicsProgram.compile("spectralgi 1\nsky=0");
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static ByteBuffer plane() {
        var q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?-320:320).putFloat(64).putFloat(i==0||i==3?-320:320)
            .putFloat(.5f).putFloat(.5f).putInt(-1);
        return q.putInt(0).flip();
    }
    static float[] camera(float x,float travel,boolean cloudy) {
        float[] c=new float[32];
        c[0]=x; c[1]=164; c[4]=-1; c[6]=1; c[11]=1;
        c[12]=.8f; c[13]=(float)W/H; c[18]=10; c[23]=400; c[27]=1;
        return DARK.apply(Environment.from(c).sun(.23f,1,.1f,1,0).sky(true,2.2f)
            .clouds(cloudy,.60f,212,56,.52f).wind(0,4).cloudTravel(travel).snapshot());
    }
    static double[] image(ByteBuffer b) {
        double[] r=new double[N];
        for(int i=0;i<N;i++) {
            float n=b.getFloat(i*16+12);
            double x=b.getFloat(i*16+4)/n;
            if(!(x>=0 && Double.isFinite(x))) throw new AssertionError("Invalid pixel "+i);
            r[i]=x;
        }
        return r;
    }
    static double[] frame(int mode,float[] c,boolean cpu) throws Exception {
        int samples=cpu?64:128;
        var b=bytes(N*16);
        if(mode<0) {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,0xff909090));
            NativeBridge.section(0,0,0,plane(),1);
            for(int i=0;i<128;i++) NativeBridge.render(0,W,H,c,1|32,4,0);
            NativeBridge.readLinear(b);
            for(int i=0;i<N;i++) b.putFloat(i*16+12,1);
        } else {
            float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,mode,.025f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(cpu) {
                NativeBridge.offlineCpuSchedule(0,samples);
                NativeBridge.offlineCpuStart(6);
                try {
                    long deadline=System.nanoTime()+60_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<deadline) Thread.sleep(10);
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(b,null,null,null);
                if(b.getFloat(12)!=samples) throw new AssertionError("Incomplete CPU run");
            } else {
                int step=mode<2?16:1;
                for(int i=0;i<samples;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
                NativeBridge.offlineRead(b,null,null,null,null);
            }
        }
        var result=image(b);
        System.out.printf(Locale.ROOT,"mode %d CPU %s mean %.7f%n",mode,cpu,mean(result));
        return result;
    }
    static void moveReference(float[] camera, double[] stationary, double[] moved) {
        // Change only the vector, leaving the clock and camera untouched.
        // Accumulating across the jump would keep most of the previous shadow.
        var env=Environment.from(camera);
        float[] a=env.cloudDisplacement(0,0).snapshot(), b=env.cloudDisplacement(72,0).snapshot();
        for(int i=0;i<60;i++) NativeBridge.render(0,W,H,i<56?a:b,1|32,4,0);
        var bytes=bytes(N*16);
        NativeBridge.readLinear(bytes);
        double response=0,norm=0;
        for(int i=0;i<N;i++) {
            double d=moved[i]-stationary[i];
            response+=d*(bytes.getFloat(i*16+4)-stationary[i]);
            norm+=d*d;
        }
        double ratio=response/norm;
        System.out.printf(Locale.ROOT,"reference displacement response %.6f%n",ratio);
        if(!(ratio>.85 && ratio<1.15)) throw new AssertionError("stale reference");
    }
    static double mean(double[] a) { return Arrays.stream(a).average().orElseThrow(); }
    static double difference(double[] a,double[] b) {
        double d=0;
        for(int i=0;i<a.length;i++) d+=Math.abs(a[i]-b[i]);
        return d/(a.length*mean(a));
    }
    static void compare(double[] a,double[] b,double eps) {
        double max=0;
        for(int x=0;x<W;x+=W/4) for(int y=0;y<H;y+=H/3) {
            double u=0,v=0;
            for(int j=y;j<y+H/3;j++) for(int i=x;i<x+W/4;i++) { u+=a[j*W+i]; v+=b[j*W+i]; }
            max=Math.max(max,Math.abs(u-v)/(N*mean(a)/12));
        }
        System.out.printf(Locale.ROOT,"regional maximum %.6f%n",max);
        if(!(max<eps)) throw new AssertionError("Mismatched cloud lighting");
    }
    public static void main(String[] args) throws Exception {
        var a=camera(0,0,true);
        var b=camera(0,72,true);
        var c=camera(72,72,true);
        // Same field after a long diagonal journey. A single float would
        // discard the fractional position and several blocks of travel.
        double period=1024.*.52f;
        var vector=Environment.from(camera(72.375f,0,true))
            .cloudDisplacement(4194304*period+72.375,-2097152*period-31.25).snapshot();
        vector[2]=-31.25f;
        NativeBridge.load();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,0xff909090));
            NativeBridge.offlineSection(0,0,0,plane(),1);
            for(int mode:new int[]{-1,0}) {
                var x=frame(mode,a,false);
                var drift=frame(mode,b,false);
                var same=frame(mode,c,false);
                var clear=frame(mode,camera(0,0,false),false);
                double[] ratio=new double[N];
                for(int i=0;i<N;i++) ratio[i]=x[i]/clear[i];
                Arrays.sort(ratio);
                double p10=ratio[N/10],p90=ratio[N*9/10];
                System.out.printf(Locale.ROOT,"mode %d shadow %.4f..%.4f changed %.6f co-moving %.6f%n",
                        mode,p10,p90,difference(x,drift),difference(x,same));
                // Real-time frame IDs advance across resets. Compare patch means instead
                // of attributing jitter differences at a sharp cloud edge to spatial drift.
                compare(x,same,.003);
                compare(x,frame(mode,vector,false),.003);
                if(mode<0) moveReference(a,x,drift);
                var lifted=Environment.from(a).convection(true).snapshot();
                lifted[18]=137;
                var grown=frame(mode,lifted,false);
                lifted[18]=86400;
                var wrapped=frame(mode,lifted,false);
                System.out.printf(Locale.ROOT,"growth %.6f wrapped %.6f%n",difference(x,grown),difference(x,wrapped));
                if(!(difference(x,grown)>.09)) throw new AssertionError("stale cloud shadow");
                compare(x,wrapped,.003);
                if(!(p10<.6 && p90>.85 && difference(x,drift)>.2))
                    throw new AssertionError("Cloud tile is flat or detached from the wind");
                if(mode==0) {
                    compare(x,frame(0,a,true),.045);
                    if(Boolean.getBoolean("all")) {
                        for(int m:new int[]{2,3,4,5,6,7}) compare(x,frame(m,a,false),m==6?.20:.08);
                        compare(x,frame(4,a,true),.08);
                    }
                }
            }
            System.out.println("PASS moving cloud shadows");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
