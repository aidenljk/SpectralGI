import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A near-field uniform emitter over a LabPBR sample. The incident column
 * is millimetres thick, keeping extinction below the precision of the test.
 * The black sample isolates the microfacet lobe at normal incidence. */
public final class ImmersionTest {
    private static final int W=48,H=32,N=W*H;
    private static final int RGB=-1,CPU=-2;
    private static final boolean REPORT=Boolean.getBoolean("reportOnly");
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.LITTLE_ENDIAN); }
    static void setup(int id,int smoothness,int albedo,boolean water) {
        setup(id,smoothness,albedo,water,0);
    }
    static void setup(int id,int smoothness,int albedo,boolean water,int pores) {
        NativeBridge.reset();
        NativeBridge.offlineReset();
        var surface=buffer(4).putInt(0,0xff000000|albedo);
        var normal=buffer(4).putInt(0,0xffff8080);
        var spec=buffer(4).putInt(0,0xff000000|pores<<16|id<<8|smoothness);
        NativeBridge.atlas(1,1,surface);
        NativeBridge.offlineAtlas(1,1,surface);
        NativeBridge.pbrAtlas(1,1,spec,normal);
        NativeBridge.offlinePbr(1,1,spec,normal);
        var mesh=buffer(200);
        for(int i=0;i<4;i++)
            mesh.putFloat(i<2?-1:1).putFloat(0).putFloat(i==0||i==3?-1:1)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        mesh.putInt(0);
        for(int i=0;i<4;i++)
            mesh.putFloat(i==1||i==2?1:-1).putFloat(.006f).putFloat(i<2?-1:1)
                .putFloat(.5f).putFloat(.5f).putInt(0xffffff|(i==0 && water?3<<24:0));
        mesh.putInt(5|(1<<18)|(1<<19)).flip();
        NativeBridge.section(0,0,0,mesh,2);
        NativeBridge.offlineSection(0,0,0,mesh.rewind(),2);
    }
    static double measure(int mode,boolean wet,float index,double angle) throws Exception {
        return measure(mode,wet,index,angle,false);
    }
    static double measure(int mode,boolean wet,float index,double angle,boolean saturate) throws Exception {
        float[] c=new float[32];
        c[1]=.003f; c[3]=(float)Math.sin(angle); c[4]=-(float)Math.cos(angle);
        c[6]=-c[4]; c[7]=c[3]; c[11]=-1; c[12]=.0001f; c[13]=(float)W/H;
        c[15]=-1; c[18]=-1; c[19]=wet?1:0; c[23]=32; c[27]=1; c[29]=1;
        if(saturate) c=Environment.from(c).wetSurfaces(true).snapshot();
        if(index>0) c=GraphicsProgram.compile("spectralgi 1\nwater=0\nindex=vec3("+index+",1.52,1.31)").apply(c);
        int count=mode==CPU?128:mode==RGB?96:mode<2?256:384;
        ByteBuffer film=buffer(N*16);
        if(mode==RGB) {
            for(int i=0;i<count;i++) NativeBridge.render(0,W,H,c,1|4|32,8,0);
            NativeBridge.readLinear(film);
        } else {
            float[] options={0,3,1,1,0,0,0,0,0,1,0,0,1,0,0,.5f,0,431,mode==CPU?0:mode,.001f,.75f,.3f,0,wet?3:0,0};
            NativeBridge.offlineBegin(W,H,options,c,null,true);
            if(mode==CPU) {
                NativeBridge.offlineCpuSchedule(0,count);
                NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+40_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<count && System.nanoTime()<end) Thread.sleep(10);
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(film,null,null,null);
            } else {
                int step=mode<2?16:1;
                for(int i=0;i<count;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
                NativeBridge.offlineRead(film,null,null,null,null);
            }
        }
        double g=0;
        for(int i=0;i<N;i++) {
            float n=film.getFloat(i*16+12);
            if(!(n>0) || (mode<2 && n!=count)) throw new AssertionError("sample count "+n);
            g+=film.getFloat(i*16+4)/(mode==RGB?1:n)/N;
        }
        System.out.printf(Locale.ROOT,"%-5s medium %8.5f angle %.1f green %.7f%n",
                mode==RGB?(index>0?"liveS":"live"):mode==CPU?"CPU":"GPU"+mode,
                wet?index>0?index:1.3335:1,Math.toDegrees(angle),g);
        if(!Double.isFinite(g)) throw new AssertionError("invalid sample");
        return g;
    }
    static void match(double got,double expected,double tolerance) {
        if(!REPORT && Math.abs(got-expected)>tolerance)
            throw new AssertionError("got "+got+" expected "+expected+" +/- "+tolerance);
    }
    static double f(double n,double medium) {
        double r=(n-medium)/(n+medium);
        return r*r;
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        boolean all=Boolean.getBoolean("all");
        try {
            double r=Math.sqrt(10./255),n=(1+r)/(1-r);
            for(boolean wet:new boolean[]{false,true}) {
                setup(10,255,0,wet);
                double expected=f(n,wet?1.3335:1);
                for(int mode:new int[]{0,CPU,RGB})
                    match(measure(mode,wet,0,0),expected,.00045);
                if(wet && all) for(int mode:new int[]{1,2,3,4,5,7})
                    match(measure(mode,true,0,0),expected,.00065);
            }
            if(!Boolean.getBoolean("fixed")) {
                for(int mode:new int[]{0,CPU,RGB}) {
                    match(measure(mode,true,(float)n,0),0,.00001);
                    match(measure(mode,true,1.13f,0),f(n,1.13),.0004);
                    // 1.8 into a 1.494 dielectric. At 70 degrees every visible
                    // facet near the smooth normal is above the critical angle.
                    match(measure(mode,true,1.8f,Math.toRadians(70)),1,.009);
                }
            }
            for(int id:new int[]{10,231,234,237,255}) {
                System.out.println("rough LabPBR "+id);
                setup(id,96,id==255?0x858585:0xffffff,true);
                double y=measure(0,true,0,0);
                if(!REPORT && !(y>.07 && y<1.015)) throw new AssertionError("passivity "+y);
                match(measure(CPU,true,0,0),y,.012);
                match(measure(RGB,true,0,0),y,.025);
            }
            // Water against a 40/64 porous diffuse sample. No sky, rain
            // or water column long enough to account for darkening.
            setup(10,15,0x808080,true,40);
            double dry=Math.pow((128./255+.055)/1.055,2.4);
            double t=(1-dry)*(1-dry)/(2*dry*(1-.625*(1-.208558)));
            double expected=(1+t-Math.sqrt(t*(t+2)))/dry;
            for(int mode:new int[]{0,CPU,RGB}) {
                double bare=measure(mode,true,0,0);
                double saturated=measure(mode,true,0,0,true);
                match(saturated/bare,expected,.045);
            }
            for(int b:new int[]{0,65,255}) {
                setup(10,15,0x808080,true,b);
                match(measure(RGB,true,0,0,true),measure(RGB,true,0,0),.003);
            }
            setup(10,15,0x808080,false,64);
            match(measure(RGB,false,0,0,true),measure(RGB,false,0,0),.003);
            if(!REPORT) System.out.println("PASS immersed dielectric, metal, pores, texture and spectral dispatch");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
