import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Cloud transmittance on unbounded rays must also reach a CPU with no local volume. */
public final class SkyDeviceTest {
    static final int W=64,H=48,N=W*H,SAMPLES=96;
    static ByteBuffer bytes(int size) {
        return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
    }
    static float[] camera(float cover,boolean bows) {
        float[] c=new float[32];
        c[1]=70; c[4]=1; c[8]=1; c[9]=1;
        c[12]=.7f; c[13]=(float)W/H; c[23]=128;
        c=Environment.from(c).sun(.95f,.26f,0,1,0).sky(true,2.2f)
                .clouds(true,cover,290,72,.8f).rainbows(bows)
                .weather(bows?.35f:0,0,0,1).night(0,0).exposure(0,1).snapshot();
        return GraphicsProgram.compile("spectralgi 1\ncloud=vec3("+cover+",1,1)").apply(c);
    }
    static double[] image(float[] c,boolean cpu) throws Exception {
        float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,31,0,.025f,.75f,.3f};
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        ByteBuffer film=bytes(N*16);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,SAMPLES);
            NativeBridge.offlineCpuStart(6);
            try {
                long deadline=System.nanoTime()+30_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<SAMPLES && System.nanoTime()<deadline) Thread.sleep(10);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            for(int i=0;i<SAMPLES;i+=16) NativeBridge.offlineRender(16,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        double[] output=new double[N*3];
        for(int i=0;i<N;i++) {
            if(film.getFloat(16*i+12)!=SAMPLES) throw new AssertionError("incomplete film");
            for(int k=0;k<3;k++) output[i*3+k]=film.getFloat(16*i+4*k)/SAMPLES;
        }
        return output;
    }
    static double compare(float cover,boolean bows) throws Exception {
        var c=camera(cover,bows);
        double[] a=image(c,false),b=image(c,true);
        double total=0,worst=0;
        for(int k=0;k<3;k++) {
            double x=0,y=0;
            for(int i=k;i<a.length;i+=3) { x+=a[i];y+=b[i]; }
            if(!(x>0 && y>0)) throw new AssertionError("invalid radiance");
            worst=Math.max(worst,Math.abs(y/x-1));
            total+=x/N;
            System.out.printf(Locale.ROOT,"%.2f bows %b channel %d GPU %.7f CPU %.7f%n",cover,bows,k,x/N,y/N);
        }
        if(worst>.012) throw new AssertionError("CPU/GPU relative mismatch "+worst);
        return total;
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,-1));
            var q=bytes(100);
            for(int i=0;i<4;i++) q.putFloat(i<2?-2:2).putFloat(65).putFloat(i==0||i==3?-2:2)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
            NativeBridge.offlineSection(0,0,0,q.putInt(0).flip(),1);
            double clear=compare(.01f,false);
            double dense=compare(1,false);
            compare(.62f,true);
            if(Math.abs(dense/clear-1)<.1) throw new AssertionError("no overcast sky");
            System.out.println("PASS spectral cloud dome on both devices");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
