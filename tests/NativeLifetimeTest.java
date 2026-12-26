import dev.spectralgi.NativeBridge;
import java.nio.*;
import java.util.Locale;

/** Exercise device release and reinitialization with actual Embree and OIDN work.
 * The stop/read boundary is used for checkpoints and must not release the film. */
public final class NativeLifetimeTest {
    static final int W=96,H=64,N=W*H;
    static ByteBuffer bytes(int n) {return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    static float denoise() {
        ByteBuffer color=bytes(12*N),a=bytes(12*N),normal=bytes(12*N),out=bytes(12*N);
        for(int i=0;i<N;++i) {
            color.putFloat(.7f).putFloat(.2f).putFloat(.05f);
            normal.putFloat(0).putFloat(1).putFloat(0);
            a.putFloat(.5f).putFloat(.5f).putFloat(.5f);
        }
        NativeBridge.denoiseOidn(W,H,color.flip(),a.flip(),normal.flip(),out);
        ByteBuffer reference=bytes(12*N);
        NativeBridge.denoiseSpectralOidn(W,H,color,a,normal,reference,false);
        if(!out.equals(reference)) throw new AssertionError("in-gamut OIDN changed");
        double sum=0;
        for(int i=0;i<N;++i) sum+=out.getFloat(i*12+4);
        if(!(sum>.15*N && sum<.25*N))throw new AssertionError("OIDN mean "+sum/N);
        return (float)(sum/N);
    }
    // An in-gamut control, two camera responses of opposite sign and
    // a mixture of the two processing paths. Include odd image widths.
    static void signed(boolean sensor, boolean mixed) {
        int w=157,h=69;
        var c=bytes(12*w*h); var a=bytes(c.capacity()); var n=bytes(c.capacity());
        var result=bytes(c.capacity()); var rgb=bytes(c.capacity());
        // XYZ = (.25,0,0) for the custom detector. Its negative green
        // cannot be represented by any mixture of the standard observer.
        float[] outside=sensor ? new float[]{.6724f,-.2555f,.0153f} : new float[]{-.11f,.49f,.72f};
        for(int i=0;i<w*h;i++) {
            boolean wet=!mixed || i%w<w/2;
            if(wet) for(float channel:outside) c.putFloat(channel);
            else c.putFloat(.63f).putFloat(.19f).putFloat(.08f);
            a.putFloat(wet?.2f:.7f).putFloat(.3f).putFloat(.4f);
            n.putFloat(0).putFloat(1).putFloat(0);
        }
        c.flip(); a.flip(); n.flip();
        int check=c.hashCode(), guide=a.hashCode(), direction=n.hashCode();
        if(mixed) NativeBridge.denoiseOidn(w,h,c,a,n,rgb);
        NativeBridge.denoiseSpectralOidn(w,h,c,a,n,result,sensor);
        if(c.hashCode()!=check || a.hashCode()!=guide || n.hashCode()!=direction)
            throw new AssertionError("denoiser modified inputs");
        double error=0,control=0;
        int count=0;
        for(int i=0;i<w*h;i++) for(int k=0;k<3;k++) {
            int pos=12*i+4*k;
            float value=result.getFloat(pos);
            if(!Float.isFinite(value)) throw new AssertionError("non-finite filter result");
            if(i%w>=16 && i%w<56 && i/w>15 && i/w<54) {
                error+=Math.abs(value-outside[k]);
                if(mixed) control+=Math.abs(value-rgb.getFloat(pos));
                count++;
            }
        }
        System.out.printf(Locale.ROOT,"Signed sensor=%s mixed=%s MAE %.6f RGB difference %.6f%n",
                sensor,mixed,error/count,control/count);
        if(!(error/count<.025 && (!mixed || control/count>.02)))
            throw new AssertionError("lost signed film channel");
    }
    static void frame() throws Exception {
        float[] c=new float[32];
        c[1]=3;c[4]=-1;c[6]=1;c[11]=1;c[12]=.7f;c[13]=(float)W/H;c[15]=1;c[17]=1;c[23]=100;
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,0xff8e8e8e));
        ByteBuffer p=bytes(100);
        for(int i=0;i<4;++i) p.putFloat(i<2?-16:16).putFloat(0).putFloat(i==0||i==3?-16:16)
            .putFloat(.5f).putFloat(.5f).putInt(-1);
        NativeBridge.offlineSection(0,0,0,p.putInt(0).flip(),1);
        NativeBridge.offlineBegin(W,H,new float[]{0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17},c,null,true);
        NativeBridge.offlineCpuSchedule(0,4);
        NativeBridge.offlineCpuStart(3);
        try {
            long end=System.nanoTime()+15_000_000_000L;
            while(NativeBridge.offlineCpuPasses()<4 && System.nanoTime()<end) Thread.sleep(4);
        } finally { NativeBridge.offlineCpuStop(); }
        ByteBuffer out=bytes(16*N);
        NativeBridge.offlineCpuRead(out,null,null,null);
        if(out.getFloat(12)!=4 || !(out.getFloat(4)>0)) throw new AssertionError("Stopped CPU film lost");
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        for(int i=0;i<3;i++) {
            try {
                frame();
                if(i==0 && !Boolean.getBoolean("skipOidn")) {
                    signed(false,true);
                    signed(false,false);
                    signed(true,false);
                }
                if(!Boolean.getBoolean("skipOidn")) System.out.printf(Locale.ROOT,"run %d OIDN G %.6f%n",i,denoise());
            } finally {NativeBridge.offlineClose();}
            if(NativeBridge.offlineCpuPasses()!=0 || NativeBridge.offlineCpuSnapshotPasses()!=0 ||
                    NativeBridge.offlineCpuNextSeed()!=0) throw new AssertionError("State survived close");
            NativeBridge.offlineClose();
        }
        System.out.println("PASS stop/read/close/reopen");
    }
}
