import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** A white panel five metres below the eye. The water boundary itself
 * is outside the image. Only the reported camera material provides its tint. */
public final class WaterTintTest {
    static final int W=48,H=32,N=W*H,SAMPLES=96;
    static final int WATER=3, PLAINS=0x3f76e403, SWAMP=0x617b6403;
    static final ByteBuffer film=memory(N*16);
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float[] camera(int medium) {
        float[] c=new float[32];
        c[1]=5; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.003f; c[13]=(float)W/H;
        c[15]=-1; c[18]=-1; c[19]=medium==0?0:1; c[23]=64; c[27]=1;
        return Environment.from(c).naturalWater(true).snapshot();
    }
    static double[] mean(int count,boolean live) {
        double[] v=new double[3];
        var f=film.asFloatBuffer();
        for(int i=0;i<N;i++) {
            float n=f.get(i*4+3);
            if(!live && n!=count) throw new AssertionError("incomplete pass "+n);
            for(int k=0;k<3;k++) v[k]+=f.get(i*4+k)/(live?1:n)/N;
        }
        System.out.printf(Locale.ROOT," %d samples %s%n",count,Arrays.toString(v));
        return v;
    }
    static double[] live(int medium,boolean packet,int frames) {
        float[] c=camera(medium);
        // RGB SUN_ONLY disables scattering events but retains their extinction.
        int flags=1|32|(packet?NativeBridge.SPECTRAL_WALK:16);
        for(int i=0;i<frames;i++) NativeBridge.renderAt(0,W,H,c,flags,8,0,medium);
        NativeBridge.readLinear(film);
        System.out.printf(Locale.ROOT,"live %s %08x",packet?"packet":"rgb",medium);
        return mean(frames,true);
    }
    static double[] path(int medium,int mode) {
        float[] settings={0,3,1,1,0,8,0,0,1,1,0,64,8,0,.012f,.5f,0,2189,Math.max(0,mode),
                .05f,.75f,.3f,0,medium&65535,medium>>>16};
        NativeBridge.offlineBegin(W,H,settings,camera(medium),null,true);
        if(mode<0) {
            NativeBridge.offlineCpuSchedule(0,SAMPLES);
            NativeBridge.offlineCpuStart(6);
            try {
                long end=System.nanoTime()+45_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<SAMPLES && System.nanoTime()<end) Thread.sleep(10);
            } catch(InterruptedException e) { throw new AssertionError(e); }
            finally { NativeBridge.offlineCpuStop(); }
            for(int i=0;i<film.capacity();i+=8) film.putLong(i,0L);
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            int step=mode<2?16:1;
            // Adaptive also launches training and measurement passes, excluded from the film.
            for(int launch=0;NativeBridge.offlinePasses()<SAMPLES;launch++) {
                if(launch>=4*SAMPLES) throw new AssertionError("offline budget stalled in mode "+mode);
                NativeBridge.offlineRender(step,0,0,W,H);
            }
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        System.out.printf(Locale.ROOT,"offline %2d %08x",mode,medium);
        return mean(SAMPLES,false);
    }
    static void same(double[] x,double[] y,double tolerance) {
        for(int k=0;k<3;k++) if(!(Math.abs(x[k]/y[k]-1)<tolerance))
            throw new AssertionError("channel "+k+" "+x[k]+" vs "+y[k]+" tolerance "+tolerance);
    }
    static void compare(int medium) {
        double[] packet=live(medium,true,SAMPLES);
        int[] modes=Boolean.getBoolean("all")?new int[]{0,-1,1,2,3,4,5,7}:new int[]{0,-1};
        for(int mode:modes) same(path(medium,mode),packet,.016);
    }
    public static void main(String[] args) {
        NativeBridge.load();
        try {
            NativeBridge.reset(); NativeBridge.offlineReset();
            var atlas=memory(4).putInt(0,-1);
            NativeBridge.atlas(1,1,atlas); NativeBridge.offlineAtlas(1,1,atlas);
            var q=memory(100);
            for(int i=0;i<4;i++) q.putFloat(i<2?-8:8).putFloat(0).putFloat(i==0||i==3?-8:8)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
            q.putInt(5|1<<18|4<<19).flip();
            NativeBridge.section(0,0,0,q,1);
            NativeBridge.offlineSection(0,0,0,q,1);
            double[] air=live(0,false,2),base=live(WATER,false,8);
            double[] a={.2644,.0565,.00979},b={.0009,.0014,.003};
            int[] nm={610,550,460};
            for(int k=0;k<3;k++) {
                double t=a[k]+.008+(.045-.00635-.008)*Math.exp(-.014*(nm[k]-440))+b[k]+.012*550/nm[k];
                if(!(Math.abs(base[k]/air[k]-Math.exp(-5*t))<3e-5)) throw new AssertionError("RGB extinction "+k);
            }
            same(base,live(PLAINS,false,16),.0001);
            // Change the material alone. The first reference sample must forget the entire old film.
            double[] swamp=live(SWAMP,false,1);
            if(!(swamp[2]<.68*base[2])) throw new AssertionError("missing underwater tint or stale history");
            same(swamp,live(SWAMP,false,16),.0001);
            compare(PLAINS); compare(SWAMP);
            System.out.println("PASS live and offline underwater camera materials");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
