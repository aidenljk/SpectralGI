import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.*;
import java.util.Locale;

/** The same wet receiver in an open court and under a raised roof. The roof can be lit from below:
 * use a single non-specular vertex so this tests the receiver without re-illumination by the roof. */
public final class WetSurfaceTest {
    static final int W=64,H=40,N=W*H;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void sheet(ByteBuffer q, float radius, float height) {
        for (int i=0;i<4;i++) q.putFloat(i<2?-radius:radius).putFloat(height).putFloat(i==0||i==3?-radius:radius)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(0);
    }
    static double render(int porosity, float water, boolean roof, boolean cpu) throws Exception {
        return receiver(porosity, roof, cpu, c ->
                Environment.from(c).wetSurfaces(true).weather(0,0,0,water).snapshot());
    }
    static double receiver(int porosity, boolean roof, boolean cpu,
                           java.util.function.UnaryOperator<float[]> edit) throws Exception {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,buffer(4).putInt(0,0xff908582));
        NativeBridge.offlinePbr(1,1,buffer(4).putInt(0,0xff000a24 | porosity<<16),buffer(4).putInt(0,0xffff8080));
        ByteBuffer q=buffer(200);
        sheet(q,32,0); if (roof) sheet(q,4,4);
        NativeBridge.offlineSection(0,0,0,q.flip(),roof?2:1);
        NativeBridge.offlineHdri(1,1,new float[]{1,1,1});
        float[] settings={1,3,1,1,0,0,0,0,0,0,0,0,1,0,.01f,.5f,0,17,0,.025f,.75f,.3f};
        float[] c=new float[32]; c[1]=2;c[4]=-1;c[6]=-1;c[11]=1;c[12]=.3f;c[13]=1.6f;
        c[15]=-1; c[17]=1; c[18]=26; c[23]=96; c[29]=1/.97f;
        var camera=edit.apply(c);
        NativeBridge.offlineBegin(W,H,settings,camera,null,true);
        int samples=cpu?160:640;
        var film=buffer(16*N);
        if (cpu) {
            NativeBridge.offlineCpuSchedule(0,samples);
            NativeBridge.offlineCpuStart(6);
            long end=System.nanoTime()+30_000_000_000L;
            try { while (NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<end) Thread.sleep(10); }
            finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            for(int k=0;k<samples;k+=16) NativeBridge.offlineRender(16,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        double avg=0;
        for(int i=0;i<N;i++) {
            if (film.getFloat(16*i+12)!=samples) throw new AssertionError("Incomplete film");
            avg+=film.getFloat(16*i+4)/samples;
        }
        return avg/N;
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            double dry=render(54,0,false,false), wet=render(54,1,false,false), cpu=render(54,1,false,true);
            double smooth=render(0,1,false,false);
            double sheltered=render(54,1,true,false), reference=render(54,0,true,false);
            System.out.printf(Locale.ROOT,"dry %.6f wet %.6f CPU %.6f sealed %.6f, under roof dry %.6f wet %.6f%n",
                    dry,wet,cpu,smooth,reference,sheltered);
            if (!(dry>wet*1.15 && smooth>wet*1.1 && wet>0 && Math.abs(cpu/wet-1)<.025 &&
                    reference>.0005 && Math.abs(sheltered/reference-1)<.0005))
                throw new AssertionError("Wet transport");
            System.out.println("PASS rain shelter, porosity and CPU / GPU");
        } finally { NativeBridge.offlineClose(); }
    }
}
