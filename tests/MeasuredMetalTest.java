import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.ModelSurface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Uniform incident radiance. Exercise the real CUDA, Embree and bidirectional metal paths. */
public final class MeasuredMetalTest {
    static final int W=64,H=40,N=W*H;
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static double[] image(int id, int smooth, int mode, boolean cpu) throws Exception {
        return image(id,smooth,mode,cpu,-1,0xff000000 | id<<8 | smooth,0);
    }
    static double[] image(int id, int smooth, int mode, boolean cpu, int albedo, int spec, int material) throws Exception {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,memory(4).putInt(0,albedo));
        NativeBridge.offlinePbr(1,1,memory(4).putInt(0,spec), memory(4).putInt(0,0xffff8080));
        NativeBridge.offlineHdri(1,1,new float[]{1,1,1});
        var floor=memory(100);
        for(int i=0;i<4;i++) {
            int x=i<2?-1:1,z=i==0||i==3?-1:1;
            floor.putFloat(x*8).putFloat(0).putFloat(z*8).putFloat(.5f+x*.4f).putFloat(.5f+z*.4f).putInt(-1);
        }
        NativeBridge.offlineSection(0,0,0,floor.putInt(material).flip(),1);
        float[] c=new float[32]; c[1]=2; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.15f; c[13]=1.6f;
        c[15]=-1; c[17]=1; c[18]=-1; c[23]=100; c[29]=1/.97f;
        float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,mode,.025f,.75f,.3f};
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        ByteBuffer film=memory(N*16);
        if(cpu) {
            NativeBridge.offlineCpuStart(6);
            try {
                long deadline=System.nanoTime()+12_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<96 && System.nanoTime()<deadline) Thread.sleep(25);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            for(int i=0;i<(mode==0?20:240);i++) NativeBridge.offlineRender(mode==0?16:1,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        var f=film.asFloatBuffer();
        double[] rgb=new double[3];
        for(int i=0;i<N;i++) {
            float samples=f.get(i*4+3);
            if(!(samples>0)) throw new AssertionError("Missing samples");
            for(int k=0;k<3;k++) rgb[k]+=f.get(i*4+k)/samples/N;
        }
        System.out.printf(Locale.ROOT,"metal %d smooth %d mode %d %s RGB %.5f %.5f %.5f%n",
                id,smooth,mode,cpu?"CPU":"GPU",rgb[0],rgb[1],rgb[2]);
        for(double v:rgb) if(!(v>0 && v<=1.05)) throw new AssertionError("Non-passive response");
        return rgb;
    }

    static void compare(double[] reference,double[] image) {
        for(int k=0;k<3;k++) if(Math.abs(image[k]/reference[k]-1)>.025)
            throw new AssertionError("Transport mismatch in channel "+k);
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            for(int i=230;i<=237;++i) {
                var color=image(i,202,0,false);
                if(i==237 && color[1]<.96) throw new AssertionError("Diffuse clamp applied to silver");
                if(i==231 && !(color[0]>2*color[2])) throw new AssertionError("Gold is not selective");
                if(i==234 && !(color[0]>1.5*color[2])) throw new AssertionError("Copper is not selective");
            }
            var rough=image(234,44,0,false);
            compare(rough,image(234,44,0,true));
            compare(rough,image(234,44,2,false));
            compare(rough,image(234,44,3,false));
            for(var metal : ModelSurface.Metal.values()) {
                int id=metal.id(), smooth=108, albedo=0xff537bac;
                int word=new ModelSurface.Conductor(metal,1-smooth/255f).material();
                var tex=image(id,smooth,0,false,albedo,0xfffe0000 | (id+8)<<8 | smooth,4);
                var quad=image(id,smooth,0,false,albedo,0x00000a28,word);
                if(!java.util.Arrays.equals(tex,quad)) throw new AssertionError("Model metal mismatch "+id);
                if(metal==ModelSurface.Metal.IRON) compare(tex,image(id,smooth,0,true,albedo,0x00000a28,word));
            }
            System.out.println("PASS measured conductor transport");
        } finally { NativeBridge.offlineClose(); }
    }
}
