import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Exercises every lazy pipeline and switches back to the first without replacing the scene. */
public final class ModuleSwitchTest {
    static final int W=96,H=64,N=W*H;
    static ByteBuffer alloc(int bytes) { return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()); }

    static void sheet(ByteBuffer mesh,float y,float span,boolean floor) {
        for (int i=0; i<4; i++) {
            float x=i>=2?span:-span, z=(i==0 || i==3)==floor?-span:span;
            mesh.putFloat(x).putFloat(y).putFloat(z).putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        mesh.putInt(floor?0:5|(24<<8));
    }
    static ByteBuffer frame(int mode,boolean dispersion) {
        float[] cam=new float[32];
        cam[1]=1.7f; cam[4]=-1; cam[6]=1; cam[11]=-1; cam[12]=.55f; cam[13]=(float)W/H;
        cam[15]=1; cam[17]=0; cam[18]=-1; cam[23]=100;
        float[] settings={0,3,1,1,0,8,1,dispersion?1:0,0,1,0,0,1,0,.012f,.5f,0,7,mode,.05f,.75f,.3f,0};
        long init=System.nanoTime();
        NativeBridge.offlineBegin(W,H,settings,cam,null,true);
        double ms=(System.nanoTime()-init)*1e-6;
        int steps=mode<2?16:mode==6?96:192;
        double gpu=0;
        for(int i=0;i<steps;++i) gpu+=NativeBridge.offlineRender(mode<2?16:1,0,0,W,H);
        ByteBuffer image=alloc(N*16);
        NativeBridge.offlineRead(image,null,null,null,null);
        System.out.printf(Locale.ROOT,"mode %d dispersion %b setup %.1f ms GPU %.1f ms passes %d%n",
            mode,dispersion,ms,gpu,NativeBridge.offlinePasses());
        return image;
    }
    static double mean(ByteBuffer image) {
        var f=image.asFloatBuffer();
        double sum=0;
        for(int y=4;y<H-4;++y) for(int x=4;x<W-4;++x) {
            int i=4*(y*W+x);
            for(int c=0;c<4;++c) if(!Float.isFinite(f.get(i+c))) throw new AssertionError("Invalid film");
            if(!(f.get(i+3)>0)) throw new AssertionError("No samples");
            sum+=f.get(i+1)/f.get(i+3);
        }
        return sum/((W-8)*(H-8));
    }
    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,alloc(4).putInt(0xffbcbcbc).flip());
            var mesh=alloc(200);
            sheet(mesh,0,10,true); sheet(mesh,3,1.4f,false);
            NativeBridge.offlineSection(0,0,0,mesh.flip(),2);
            var reference=frame(0,false);
            double r=mean(reference);
            if(!(r>.1)) throw new AssertionError("Test scene dark");
            for (int i:new int[]{1,2,3,4,5,7,6,7}) {
                double ratio=mean(frame(i,i==7))/r;
                System.out.printf(Locale.ROOT,"mode %d ratio %.5f%n",i,ratio);
                if (!(Math.abs(1-ratio)<(i==6?.10:.055))) throw new AssertionError("Mode "+i+" ratio "+ratio);
            }
            if(!reference.equals(frame(0,false))) throw new AssertionError("Repeated PT has changed");
            System.out.println("PASS all module transitions");
        } finally { NativeBridge.offlineClose(); }
    }
}
