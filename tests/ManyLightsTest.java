import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * Identical 1.2 m ceiling light represented by 1 to 4096 quads. The mean
 * cannot depend on tessellation. In SPECTRALGI_READ_SAMPLE=1 mode compare
 * uncapped single-frame moments as well as the integrated linear signal.
 */
public final class ManyLightsTest {
    static final int W=96,H=54,N=W*H;
    static final boolean RAW=System.getenv("SPECTRALGI_READ_SAMPLE")!=null;
    static final boolean LEGACY="0".equals(System.getenv("SPECTRALGI_LIGHT_TREE"));
    static ByteBuffer mem(int n) {return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    static final ByteBuffer film=mem(16*N);
    static void setup(int side,int origin) {
        NativeBridge.reset(); NativeBridge.offlineReset();
        NativeBridge.origin(origin,origin); NativeBridge.offlineOrigin(origin,origin);
        var atlas=mem(4).putInt(0,-1);
        NativeBridge.atlas(1,1,atlas); NativeBridge.offlineAtlas(1,1,atlas);
        var quads=mem(100*(side*side+1));
        for(int i=0;i<4;i++)
            vertex(quads,i>=2?16:-16,0,i==0||i==3?-16:16);
        quads.putInt(0);
        for(int z=0;z<side;z++) for(int x=0;x<side;x++) {
            for(int i=0;i<4;i++)
                vertex(quads,(x+(i==1||i==2?1:0))*1.2f/side-.6f,8,
                        (z+(i>=2?1:0))*1.2f/side-.6f);
            quads.putInt(5|(1<<18)|(128<<19));
        }
        quads.flip();
        NativeBridge.section(origin/16,0,origin/16,quads,1+side*side);
        NativeBridge.offlineSection(origin/16,0,origin/16,quads.rewind(),1+side*side);
    }
    static void vertex(ByteBuffer b,float x,float y,float z) {
        b.putFloat(x).putFloat(y).putFloat(z).putFloat(.5f).putFloat(.5f).putInt(0x00ffffff);
    }
    static float[] camera() {
        float[] c=new float[32];
        c[1]=3;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.26f;c[13]=(float)W/H;
        c[15]=-1;c[18]=-1;c[23]=48;c[27]=1;c[29]=1;
        return c;
    }
    static double live(int side,boolean reuse,int samples) {
        float[] c=camera();
        double m=0,m2=0,peak=0;
        int frames=0;
        for(int f=0;f<samples;f++) {
            NativeBridge.render(0,W,H,c,reuse?1|4|256:1|4|32,6,0);
            if(!RAW && f<samples-1) continue;
            if(reuse && f<16) continue;
            frames++;
            NativeBridge.readLinear(film);
            for(int i=0;i<N;i++) {
                double v=film.getFloat(16*i+4);
                m+=v;m2+=v*v;peak=Math.max(peak,v);
            }
        }
        int count=NativeBridge.lightCount();
        if(count!=(LEGACY?Math.min(256,side*side):side*side)) throw new AssertionError("missing emitters "+count);
        double y=m/(frames*N),cv=Math.sqrt(m2/(frames*N)-y*y)/y;
        System.out.printf(Locale.ROOT,"live %d active %d reuse=%b green %.7f cv %.5f peak %.2f%n",
                side*side,count,reuse,y,cv,peak);
        return y;
    }
    static double offline(int mode,int samples) throws Exception {
        float[] settings={0,3,1,1,0,8,1,1,0,1,0,0,1,0,.012f,.5f,0,509,Math.max(0,mode),.05f,.75f,.3f,0};
        NativeBridge.offlineBegin(W,H,settings,camera(),null,true);
        if(mode<0) {
            NativeBridge.offlineCpuSchedule(0,samples); NativeBridge.offlineCpuStart(6);
            try {
                long end=System.nanoTime()+45_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<end) Thread.sleep(10);
                if(NativeBridge.offlineCpuPasses()!=samples) throw new AssertionError("CPU render timeout");
            } finally {NativeBridge.offlineCpuStop();}
            // CPU read adds to an existing GPU sum for mixed-device jobs.
            for(int i=0;i<4*N;i++) film.putFloat(i*4,0);
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            int step=mode<2?8:1;
            for(int n=0;n<samples;n+=step) NativeBridge.offlineRender(step,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        double mean=0;
        for(int i=0;i<N;i++) {
            if(film.getFloat(16*i+12)!=samples) throw new AssertionError("film count "+film.getFloat(16*i+12)+" vs "+samples);
            mean+=film.getFloat(16*i+4)/(double)(N*samples);
        }
        System.out.printf(Locale.ROOT,"offline %d green %.7f%n",mode,mean);
        return mean;
    }
    static void agree(double result,double target,double tolerance) {
        if(!(Math.abs(result/target-1)<tolerance)) throw new AssertionError("relative difference "+(result/target-1));
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load(); NativeBridge.loadOffline();
        try {
            int frames=Integer.getInteger("frames",128);
            setup(1,0);
            double reference=live(1,false,frames);
            if(!(reference>.01)) throw new AssertionError("black reference");
            for(int side:new int[]{5,16,23,64}) {
                setup(side,side==23?29999872:0);
                double y=live(side,false,frames);
                if(!LEGACY) agree(y,reference,.012);
                if(RAW) {
                    double reuse=live(side,true,frames);
                    if(!LEGACY) agree(reuse,reference,.022);
                }
            }
            if(!Boolean.getBoolean("liveOnly")) {
                double gpu=offline(0,128);
                agree(gpu,reference,.025);
                agree(offline(-1,64),gpu,.015);
                if(Boolean.getBoolean("all")) for(int m:new int[]{2,3,4,5}) agree(offline(m,192),gpu,.035);
            }
            System.out.println(LEGACY?"baseline only":"PASS tessellation invariance, dense light selection and MIS");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
