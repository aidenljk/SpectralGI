import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Only the air between the eye and the black horizontal baffle is visible.
 * The luminous channel is outside the field of view. No cloud volume is needed. */
public final class StrokeAirTest {
    static final GraphicsProgram BLACK = GraphicsProgram.compile("spectralgi 1\nsky=0\nkey=0\nbsdf=0");
    static final int W=40, H=28, SAMPLES=24;
    static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    static double render(float flash, float drops, boolean cpu) throws Exception {
        float[] lens = new float[32];
        lens[1]=24; lens[4]=-1; lens[6]=1; lens[11]=-1;
        lens[12]=.15f; lens[13]=(float)W/H; lens[18]=5; lens[23]=64;
        float[] c = BLACK.apply(Environment.from(lens).sun(0,-1,0,0,0).sky(true,2)
                .rain(1).weather(drops,1,flash,0).precipitation(true,1)
                .lightning(38,0,0,42,5000,71).snapshot());
        float[] settings={0,3,1,1,0,8,1,1,0,1,0,0,1,0,.012f,.5f,0,509,0,.05f,.75f,.3f,0};
        var film=bytes(W*H*16);
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        if (cpu) {
            NativeBridge.offlineCpuSchedule(0,SAMPLES);
            NativeBridge.offlineCpuStart(6);
            try {
                long end=System.nanoTime()+50_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<SAMPLES && System.nanoTime()<end) Thread.sleep(10);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            NativeBridge.offlineRender(SAMPLES,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        double y=0, peak=0;
        for(int i=0;i<W*H;i++) {
            if(film.getFloat(i*16+12)!=SAMPLES) throw new AssertionError("unfinished film");
            y+=film.getFloat(i*16+4);
            peak=Math.max(peak,film.getFloat(i*16+4)/SAMPLES);
        }
        y/=W*H*SAMPLES;
        System.out.printf(Locale.ROOT,"CPU=%b flash=%.1f drops=%.1f mean G=%.9f peak %.7f%n",cpu,flash,drops,y,peak);
        return y;
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,0xff000000));
            var q=bytes(100);
            for(int i=0;i<4;i++) q.putFloat(i<2?-48:48).putFloat(0).putFloat(i==0||i==3?-48:48)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
            NativeBridge.offlineSection(0,0,0,q.putInt(0).flip(),1);
            double dark=render(0,1,false);
            for(float drops:new float[]{1,-1,0}) {
                double gpu=render(1,drops,false), cpu=render(1,drops,true);
                if (!(gpu>1.e-6 && Math.abs(cpu/gpu-1)<.01)) throw new AssertionError("air pulse mismatch");
            }
            if (Math.abs(dark)>1e-6) throw new AssertionError("baffle light leak");
            System.out.println("PASS flash in front of a black receiver with rain, snow and dry air");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
