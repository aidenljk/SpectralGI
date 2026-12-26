import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A lightning channel beside a white receiver, with a black atlas at
 *  the channel's dummy UV. Compare direct hits, scattering and removal. */
public final class LightningTest {
    static final int W=64,H=36,N=W*H;
    static ByteBuffer mem(int n) {return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    static void setup(int origin) {
        NativeBridge.reset(); NativeBridge.offlineReset();
        NativeBridge.origin(origin,origin); NativeBridge.offlineOrigin(origin,origin);
        var atlas=mem(8).putInt(0,-1).putInt(4,0xff000000);
        NativeBridge.atlas(2,1,atlas); NativeBridge.offlineAtlas(2,1,atlas);
        var b=mem(100);
        for(int i=0;i<4;i++) b.putFloat(i>=2?16:-16).putFloat(0).putFloat(i==0||i==3?-16:16)
                .putFloat(.25f).putFloat(.5f).putInt(-1);
        b.putInt(0).flip();
        NativeBridge.section(origin/16,0,origin/16,b,1);
        NativeBridge.offlineSection(origin/16,0,origin/16,b.rewind(),1);
    }
    static float[] camera(float power,boolean direct,int seed) {
        float[] c=new float[32];
        c[1]=3;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.3f;c[13]=(float)W/H;
        c[15]=-1;c[18]=-1;c[23]=32;c[27]=1;
        if(direct) {
            c[1]=.145f;c[4]=0;c[3]=1;c[6]=0;c[8]=1;c[10]=1;c[11]=0;c[12]=.00015f;
        }
        return Environment.from(c).lightning(4,.125f,0,10,power,seed).snapshot();
    }
    static double measure(int mode,float power,boolean direct,int seed,int samples) throws Exception {
        float[] c=camera(power,direct,seed);
        ByteBuffer film=mem(N*16);
        if(mode==-1) {
            for(int i=0;i<samples;i++) NativeBridge.render(0,W,H,c,1|4|32,8,0);
            NativeBridge.readLinear(film);
            if(NativeBridge.lightCount()!=(power>0?234:0))
                throw new AssertionError("wrong emitter count "+NativeBridge.lightCount());
        } else {
            float[] settings={0,3,1,1,0,8,1,1,0,1,0,0,1,0,.012f,.5f,0,509,Math.max(0,mode),.05f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(mode==-2) {
                NativeBridge.offlineCpuSchedule(0,samples); NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+45_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<end) Thread.sleep(10);
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(film,null,null,null);
            } else {
                int batch=mode<2?16:1;
                for(int i=0;i<samples;i+=batch) NativeBridge.offlineRender(batch,0,0,W,H);
                NativeBridge.offlineRead(film,null,null,null,null);
            }
        }
        double y=0;
        for(int i=0;i<N;i++) {
            float n=film.getFloat(16*i+12);
            if(n!=samples) throw new AssertionError("history count "+n+" expected "+samples);
            y+=film.getFloat(16*i+4)/(mode==-1?1:n)/N;
        }
        System.out.printf(Locale.ROOT,"mode %d power %.1f seed %d direct %b green %.7f%n",mode,power,seed,direct,y);
        return y;
    }
    static void check(double got,double want,double error) {
        if(!(Math.abs(got/want-1)<error)) throw new AssertionError("got "+got+", expected "+want);
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            setup(0);
            double base=measure(0,0,false,22,128);
            double pt=measure(0,1200,false,22,256);
            if(!(pt>base+.4)) throw new AssertionError("no illumination");
            check(measure(0,600,false,22,256)-base,.5*(pt-base),.02);
            check(measure(-2,1200,false,22,128),pt,.035);
            check(measure(-1,1200,false,22,128),pt,.045);
            check(measure(-1,0,false,22,64),base,.16);
            check(measure(0,0,false,22,128),base,.001);
            double x=225./255, channel=1200*Math.pow((x+.055)/1.055,2.4);
            check(measure(-1,1200,true,22,16),channel,.02);
            check(measure(0,1200,true,22,64),channel,.02);
            setup(29_999_872);
            check(measure(0,1200,false,22,256),pt,.006);
            check(measure(-1,1200,true,22,16),channel,.02);
            if(Boolean.getBoolean("all")) for(int m:new int[]{2,3,4,5}) check(measure(m,1200,false,22,384),pt,.045);
            System.out.println("PASS luminous channels, CPU/GPU, power, removal, history and rebase");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
