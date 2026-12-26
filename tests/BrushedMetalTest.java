import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A small solar disc above a polished iron coupon. Rotate just one axis.
 * Compare a direct camera walk, a bidirectional walk and the CPU implementation. */
public final class BrushedMetalTest {
    static final int W=48,H=32,N=W*H,SPP=96;
    static ByteBuffer memory(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }
    static void setup() {
        NativeBridge.reset(); NativeBridge.offlineReset();
        var albedo=memory(4).putInt(0,-1);
        var spec=memory(4).putInt(0,0xff000000 | (230<<8) | 143);
        var normal=memory(4).putInt(0,0xffff8080);
        NativeBridge.atlas(1,1,albedo); NativeBridge.offlineAtlas(1,1,albedo);
        NativeBridge.pbrAtlas(1,1,spec,normal); NativeBridge.offlinePbr(1,1,spec,normal);
        var q=memory(100);
        for(int i=0;i<4;i++) q.putFloat(i>=2?8:-8).putFloat(0).putFloat(i==0||i==3?-8:8)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        NativeBridge.section(0,0,0,q.putInt(0).flip(),1);
        NativeBridge.offlineSection(0,0,0,q.rewind(),1);
    }
    static double measure(int mode,String axis,boolean rotate) throws Exception {
        // CPU readback adds to existing GPU samples. Start every measurement from zero.
        ByteBuffer film=memory(N*16);
        float[] c=new float[32];
        c[1]=1; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.003f; c[13]=(float) W/H;
        c[rotate?16:14]=.31f; c[15]=(float)Math.sqrt(1-.31*.31); c[17]=1;
        c[18]=-1; c[23]=40; c[27]=1;
        String program="spectralgi 1\nsky=0\nkey=1\nroughness=.46\nnormal=vec3(0,1,0)\n";
        if(!axis.isEmpty()) program+="tag=metal_id\nanisotropy="+axis+"*step(229,tag)";
        GraphicsProgram p=GraphicsProgram.compile(program);
        if(p.requiresSpectralWalk()) throw new AssertionError("angular lobe requires no wavelength override");
        c=p.apply(c);
        if(mode==-1 || mode==-3) {
            int flags=1|32|(mode==-1?NativeBridge.SPECTRAL_WALK:0);
            for(int i=0;i<SPP;i++) NativeBridge.render(0,W,H,c,flags,6,0);
            NativeBridge.readLinear(film);
        } else {
            float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,157,Math.max(mode,0),.05f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(mode==-2) {
                NativeBridge.offlineCpuSchedule(0,SPP);
                NativeBridge.offlineCpuStart(6);
                try {
                    long limit=System.nanoTime()+90_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<SPP && System.nanoTime()<limit) Thread.sleep(10);
                    if(NativeBridge.offlineCpuPasses()<SPP) throw new AssertionError("CPU timeout");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(film,null,null,null);
            } else {
                int step=mode<2?8:1;
                for(int i=0;i<SPP;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
                NativeBridge.offlineRead(film,null,null,null,null);
            }
        }
        double sum=0;
        for(int i=0;i<N;i++) {
            float n=film.getFloat(i*16+12);
            if(mode==-2 && n!=SPP) throw new AssertionError("unexpected CPU sample count");
            if(!(n>0)) throw new AssertionError("empty sample");
            sum+=film.getFloat(i*16+4)/(mode==-1 || mode==-3?1:n);
        }
        double y=sum/N;
        if(!(y>0 && Double.isFinite(y))) throw new AssertionError("invalid reflection "+y);
        System.out.printf(Locale.ROOT,"mode %d axis %s rotate %s green %.8f%n",mode,axis,rotate,y);
        return y;
    }
    static void agree(double x,double y,double limit) {
        if(Math.abs(x/y-1)>limit) throw new AssertionError("inconsistent lobe "+x+" vs "+y);
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            setup();
            String x="vec3(1,0,0)",z="vec3(0,0,1)";
            double flat=measure(0,"",false);
            agree(measure(0,"0",false),flat,.003);
            agree(measure(0,"vec3(0,1,0)",false),flat,.003);
            double low=measure(0,x,false),high=measure(0,z,false);
            if(high<8*low) throw new AssertionError("missing anisotropy");
            agree(measure(0,x,true),high,.015);
            agree(measure(0,"-"+x,false),low,.015);
            for(int m:Boolean.getBoolean("all")?new int[]{-3,-2,-1,1,2,3,4,5,7,6}:new int[]{-3,-2,-1,2}) {
                double a=measure(m,x,false), b=measure(m,z,false);
                agree(a/b,low/high,m==6?.12:.035);
                if(m!=-3) agree(b,high,m==6?.12:.035);
            }
            System.out.println("PASS brushed conductor orientation, reciprocal sampling and film consistency");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
