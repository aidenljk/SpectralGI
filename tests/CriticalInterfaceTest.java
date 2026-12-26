import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.StandardObserver;
import java.nio.*;
import java.util.*;

/** BK7 seen from the inside at angles where TIR takes only part of the spectrum.
 *  Compare the raw film with direct integration of Snell, Fresnel and the sensor.
 *  The camera is 0.01 blocks below glass; its absorption is negligible here. */
public final class CriticalInterfaceTest {
    static final int W=40,H=32,N=W*H;
    static double[] integral(double rad) {
        double x=0,y=0,z=0, si=Math.sin(rad),ci=Math.cos(rad);
        final double step=.025;
        for(double l=360+step/2;l<830;l+=step) {
            double u=l*l*1.e-6;
            double n=Math.sqrt(1+1.03961212*u/(u-.00600069867)+.231792344*u/(u-.0200179144)+1.01046945*u/(u-103.560653));
            if(n*si>=1)continue;
            double ct=Math.sqrt(1-n*n*si*si),s=(n*ci-ct)/(n*ci+ct),p=(ci-n*ct)/(ci+n*ct);
            double f=(1-.5*(s*s+p*p))*n*n*step;
            var response=StandardObserver.rgb(l);
            x+=f*response.r(); y+=f*response.g(); z+=f*response.b();
        }
        return new double[]{x,y,z};
    }
    static ByteBuffer bytes(int n) {return ByteBuffer.allocateDirect(n).order(ByteOrder.LITTLE_ENDIAN);}
    static void setup() {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,-1));
        ByteBuffer b=bytes(100);
        for(int k=0;k<4;++k)b.putFloat(k<2?-1:1).putFloat(0).putFloat(k==0||k==3?-1:1)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        NativeBridge.offlineSection(0,0,0,b.putInt(1).flip(),1);
        float[] dome=new float[3*128];
        Arrays.fill(dome,0,3*72,1);
        NativeBridge.offlineHdri(1,128,dome);
    }
    static double measure(double angle,int mode,boolean cpu) throws Exception {
        double r=Math.toRadians(angle);
        float[] c=new float[32];
        c[1]=-.01f; c[3]=(float)Math.sin(r);c[4]=(float)Math.cos(r);c[6]=c[4];c[7]=-c[3];c[11]=1;
        c[12]=.000001f;c[13]=(float)W/H;c[15]=-1;c[17]=1;c[18]=-1;c[23]=8;c[29]=1/.97f;
        float[] settings={0,3,1,1,0,0,1,0,0,1,0,0,1,0,.01f,.5f,0,234,mode,.04f,.75f,.3f,0,1,0};
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        int count=cpu?384:mode<2?1536:768;
        ByteBuffer b=bytes(N*16);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,count);
            NativeBridge.offlineCpuStart(6);
            try {
                long limit=System.nanoTime()+40_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<count && System.nanoTime()<limit)Thread.sleep(10);
            } finally {NativeBridge.offlineCpuStop();}
            NativeBridge.offlineCpuRead(b,null,null,null);
        } else {
            int step=mode<2?32:1;
            for(int i=0;i<count;i+=step)NativeBridge.offlineRender(step,0,0,W,H);
            NativeBridge.offlineRead(b,null,null,null,null);
        }
        double[] actual=new double[3],expected=integral(r);
        for(int i=0;i<N;i++)for(int k=0;k<3;k++)
            actual[k]+=b.getFloat(16*i+k*4)/b.getFloat(16*i+12)/N;
        double max=0;
        for(int i=0;i<3;i++)max=Math.max(max,Math.abs(actual[i]-expected[i]));
        System.out.printf(Locale.ROOT,"angle %.3f mode %d CPU %b film %.5f %.5f %.5f ref %.5f %.5f %.5f max %.5f%n",
                angle,mode,cpu,actual[0],actual[1],actual[2],expected[0],expected[1],expected[2],max);
        return max;
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            setup();
            boolean ok=true;
            for(double angle:new double[]{40.8,41.05,41.15,41.25,41.34,41.6})ok&=measure(angle,0,false)<.012;
            ok&=measure(41.15,0,true)<.016;
            if(Boolean.getBoolean("all"))for(int mode:new int[]{2,3,4,5})ok&=measure(41.15,mode,false)<.042;
            if(!ok)throw new AssertionError("mixed critical angles");
            System.out.println("PASS wavelength-dependent total internal reflection");
        } finally {NativeBridge.offlineClose();}
    }
}
