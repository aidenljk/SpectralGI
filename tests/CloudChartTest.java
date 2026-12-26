import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.*;
import java.util.Locale;

/** Direct sunlight on a horizontal plane and a black baffle seen through the
 * cloud layer. The chart covers half a period, including a seam through the camera. */
public final class CloudChartTest {
    static final int W=64,H=32;
    static final GraphicsProgram WEATHER = GraphicsProgram.compile("""
            spectralgi 1
            sky = 0
            cloud = vec3(step(.5,uv.x) * step(.5,time),.94,1)
            """);

    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void receiver(boolean black) {
        int color=black ? 0xff000000 : 0xff909090;
        NativeBridge.atlas(1,1,bytes(4).putInt(0,color));
        NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,color));
        var q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?-480:480).putFloat(64).putFloat(i==0||i==3?-480:480)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(0).flip();
        NativeBridge.section(0,0,0,q,1);
        NativeBridge.offlineSection(0,0,0,q.rewind(),1);
    }
    static float[] camera(boolean high, float time, float travel, float x) {
        float[] c=new float[32];
        c[0]=x; c[1]=high?310:154; c[4]=-1; c[6]=1; c[11]=1; c[12]=high?.46f:.68f; c[13]=(float)W/H;
        c[18]=time; c[23]=700; c[27]=1;
        var env=Environment.from(c).sun(0,1,0,1,0).sky(true,2.2f)
                .clouds(true,0,192,82,.5f).wind(0,3).cloudTravel(travel);
        return WEATHER.apply(env.snapshot());
    }
    record Sides(double west,double east) {}
    static Sides frame(int device, boolean high, float time, float travel, float x) throws Exception {
        float[] c=camera(high,time,travel,x);
        int n=high?16:32;
        var image=bytes(W*H*16);
        if (device==0) {
            for (int i=0;i<n;i++) NativeBridge.render(0,W,H,c,33,4,0);
            NativeBridge.readLinear(image);
        } else {
            float[] cfg={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,0,.025f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,cfg,c,null,true);
            if (device==1) {
                NativeBridge.offlineRender(n,0,0,W,H);
                NativeBridge.offlineRead(image,null,null,null,null);
            } else {
                NativeBridge.offlineCpuSchedule(0,n);
                NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+90_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<n && System.nanoTime()<end) Thread.sleep(10);
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(image,null,null,null);
            }
        }
        // Leave a margin for the finite disc, ray footprint and 3D shear.
        double west=0,east=0;
        for(int row=0;row<H;row++) for(int col=0;col<W;col++) {
            int k=(row*W+col)*16;
            double count=device==0?1:image.getFloat(k+12);
            double g=image.getFloat(k+4)/count;
            if (!(Double.isFinite(g) && count==(device==0?1:n))) throw new AssertionError("bad film");
            if (col<20) west+=g/(20*H);
            if (col>=W-20) east+=g/(20*H);
        }
        System.out.printf(Locale.ROOT,"device %d high %b t %.0f travel %.0f x %.0f  west %.6f east %.6f%n",
                device,high,time,travel,x,west,east);
        return new Sides(west,east);
    }
    static void check(boolean ok,String why) { if (!ok) throw new AssertionError(why); }
    static boolean close(double a,double b,double rel) { return Math.abs(a-b)<rel*Math.max(.001,Math.abs(b)); }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            NativeBridge.reset(); NativeBridge.offlineReset();
            receiver(false);
            for(int device=0;device<=1;device++) {
                var clear=frame(device,false,0,0,0);
                var west=frame(device,false,1,0,0);
                var east=frame(device,false,1,256,0);
                var moved=frame(device,false,1,128,128);
                var again=frame(device,false,0,0,0);
                check(clear.east>.01 && close(clear.west,clear.east,.035),"clear sky symmetry");
                check(west.west<.35*clear.west && close(west.east,clear.east,.05),"west shadow");
                check(east.east<.35*clear.east && close(east.west,clear.west,.05),"east shadow");
                check(Math.abs(moved.west-west.west)<.025*clear.west && close(moved.east,west.east,.04),"advection");
                check(close(again.west,clear.west,.04),"time not invalidating the shadow cache");
            }
            receiver(true);
            var gpu=frame(1,true,1,0,0);
            var cpu=frame(2,true,1,0,0);
            check(gpu.west>gpu.east+.04 && close(gpu.west,cpu.west,.025),"finite chart lighting");
            System.out.println("PASS cloud chart, scripted cache invalidation, shadows, advection and CPU volume");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
