import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** The same _s mask must affect an emitter hit, next-event sampling and paths starting at a light. */
public final class EmissionMapTest {
    static final int W=64, H=40, N=W*H;
    static final int LAMP=5 | (20<<8) | (1<<17);
    static ByteBuffer buffer(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }

    static void quad(ByteBuffer q, int kind, float u, float y, float width, boolean up) {
        for (int i=0;i<4;i++) {
            float x=i<2?-width:width, z=(i==0 || i==3)==up?-width:width;
            q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(0xffffff);
        }
        q.putInt(kind);
    }
    static double render(int emission, int mode, boolean direct, boolean cpu, boolean hole) throws Exception {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(2,1,buffer(8).putInt(hole?0xffffff:-1).putInt(0xffbbbbbb).flip());
        NativeBridge.offlinePbr(2,1,buffer(8).putInt((emission<<24)|0xa28).putInt(0xff000a28).flip(),
                buffer(8).putInt(0xffff8080).putInt(0xffff8080).flip());
        NativeBridge.offlineHdri(1,1,new float[]{0,0,0});
        ByteBuffer q=buffer(200);
        int material=LAMP | (hole?1<<16:0);
        if (direct) quad(q,material,.25f,0,6,true);
        else {
            quad(q,0,.75f,0,8,true);
            quad(q,material,.25f,3,1.25f,false);
        }
        NativeBridge.offlineSection(0,0,0,q.flip(),q.limit()/100);
        float[] c=new float[32];
        c[1]=2; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.3f; c[13]=(float)W/H;
        c[15]=-1; c[17]=1; c[18]=-1; c[23]=100; c[29]=1;
        float[] settings={0,3,1,1,0,5,0,0,0,1,0,0,1,0,.01f,.5f,0,17,mode,.025f,.75f,.3f};
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        ByteBuffer image=buffer(N*16);
        if (cpu) {
            NativeBridge.offlineCpuStart(6);
            long deadline=System.nanoTime()+12_000_000_000L;
            try { while (NativeBridge.offlineCpuPasses()<64 && System.nanoTime()<deadline) Thread.sleep(10); }
            finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(image,null,null,null);
        } else {
            int spp=direct?32:192;
            for(int i=0;i<spp;) {
                int batch=mode==0?16:1;
                NativeBridge.offlineRender(batch,0,0,W,H);
                i+=batch;
            }
            NativeBridge.offlineRead(image,null,null,null,null);
        }
        var f=image.asFloatBuffer();
        double green=0;
        for(int i=0;i<N;i++) green+=f.get(i*4+1)/f.get(i*4+3)/N;
        System.out.printf(Locale.ROOT,"alpha %3d mode %d %s %s green %.5f%n", emission, mode,
                cpu?"CPU":"GPU", direct?"hit":"illuminated",green);
        return green;
    }
    static void close(double actual, double target) {
        if (!(Math.abs(actual-target)<=Math.max(1e-7,.025*target)))
            throw new AssertionError("Expected "+target+", got "+actual);
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            for(int a:new int[]{0,127,254,255}) close(render(a,0,true,false,false),a==255?0:5.*a/254);
            close(render(254,0,true,false,true),0);
            double reflected=render(254,0,false,false,false);
            if (!(reflected>.05)) throw new AssertionError("Missing reflected light");
            for(int mode:new int[]{0,2,3}) close(render(127,mode,false,false,false),reflected*.5);
            close(render(127,0,false,true,false),reflected*.5);
            close(render(254,0,false,false,true),0);
            System.out.println("PASS LabPBR emission");
        } finally { NativeBridge.offlineClose(); }
    }
}
