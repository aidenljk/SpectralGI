import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.*;
import java.util.Locale;

/** Headless weather, direct illumination and CPU/GPU agreement on a receiver. */
public final class AtmosphereTest {
    static final int W=192,H=108,N=W*H;
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static ByteBuffer plane() {
        var q=memory(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?-64:64).putFloat(61).putFloat(i==0||i==3?-64:64)
            .putFloat(.5f).putFloat(.5f).putInt(-1);
        return q.putInt(0).flip();
    }
    static Environment camera(boolean night) {
        float[] c=new float[32];
        c[1]=63; c[4]=.6f; c[5]=.8f; c[6]=-1; c[10]=.8f; c[11]=-.6f;
        c[12]=.56f; c[13]=(float)W/H; c[14]=.6f; c[15]=night?-.8f:.8f;
        c[17]=night?0:1; c[18]=12; c[23]=160; c[24]=night?.6f:0; c[27]=night?64:1; c[29]=1;
        return Environment.from(c).sky(true,2.2f).wind(.42f,5);
    }
    static double mean(float[] f) { double s=0; for (float v:f)s+=v; return s/f.length; }
    static double delta(float[] a,float[] b) {
        double d=0;
        for (int i=0;i<N;i++) d+=Math.abs(a[i]-b[i]);
        return d/(N*mean(a));
    }
    static float[] view(String tag,float[] c) {
        NativeBridge.render(0,W,H,c,1,4,0);
        ByteBuffer image=memory(16*N);
        NativeBridge.readLinear(image);
        var pixels=image.asFloatBuffer();
        float[] f=new float[N];
        for(int i=0;i<N;++i) {
            for(int k=0;k<3;k++) if(!Float.isFinite(pixels.get(i*4+k)) || pixels.get(i*4+k)<0)
                throw new AssertionError(tag+" invalid radiance");
            f[i]=pixels.get(i*4+1);
        }
        System.out.printf(Locale.ROOT,"%s mean G %.7f%n",tag,mean(f));
        return f;
    }
    static double illumination(String tag, Environment env,boolean cpu) throws Exception {
        final int w=64,h=40,n=w*h,samples=cpu?192:512;
        float[] c=env.snapshot();
        c[4]=-1; c[5]=c[10]=0; c[11]=1;
        float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,0,.025f,.75f,.3f};
        NativeBridge.offlineBegin(w,h,settings,c,null,true);
        ByteBuffer film=memory(16*n);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,samples);
            NativeBridge.offlineCpuStart(6);
            try {
                long deadline=System.nanoTime()+30_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<deadline) Thread.sleep(10);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            for(int i=0;i<samples;i+=16) NativeBridge.offlineRender(16,0,0,w,h);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        double s=0;
        for(int i=0;i<n;++i) {
            if(film.getFloat(i*16+12)!=samples) throw new AssertionError("Incomplete");
            s+=film.getFloat(i*16+4)/samples;
        }
        System.out.printf(Locale.ROOT,"%s floor mean G %.7f%n",tag,s/n);
        return s/n;
    }
    public static void main(String[] args) throws Exception {
        var sky=camera(false); var cloud=camera(false).clouds(true,.52f,192,62,1);
        var dark=camera(false).rain(1).clouds(true,.58f,192,62,1).weather(1,1,0,1);
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,memory(4).putInt(0,0xffaaaaaa));
            var free=view("empty sky",sky.snapshot());
            NativeBridge.section(0,0,0,plane(),1);
            var a=view("clear",sky.snapshot());
            var b=view("clouds",cloud.snapshot());
            var f=view("frozen",cloud.snapshot());
            var c=view("wind",camera(false).clouds(true,.52f,192,62,1).cloudTravel(320).snapshot());
            var d=view("storm",dark.snapshot());
            var l=view("flash",camera(false).clouds(true,.58f,192,62,1).rain(1).weather(1,1,1,1).snapshot());
            var e=view("night",camera(true).night(1,0).snapshot());
            var g=view("aurora",camera(true).night(1,2).snapshot());
            System.out.printf(Locale.ROOT,"cloud change %.4f frozen %.6f wind %.4f aurora %.4f%n",
                    delta(a,b),delta(b,f),delta(b,c),delta(e,g));
            if (!(mean(a)>.04 && delta(a,free)<.001 && delta(a,b)>.05 && delta(b,f)<.001 && delta(b,c)>.05 &&
                    mean(l)>mean(d)*2 && mean(e)<mean(a)*.2 && mean(g)>mean(e)*1.05))
                throw new AssertionError("Weather response");
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,memory(4).putInt(0,0xffaaaaaa));
            NativeBridge.offlineSection(0,0,0,plane(),1);
            double sun=illumination("clear",sky,false);
            double storm=illumination("storm",dark,false);
            double cpu=illumination("storm CPU",dark,true);
            if (!(sun>storm*1.4 && storm>0 && Math.abs(cpu/storm-1)<.035)) throw new AssertionError("Weather lighting");
            NativeBridge.offlineHdri(1,1,new float[]{1,1,1});
            var h1=camera(false);var h2=camera(false).clouds(true,.98f,192,62,1);
            if (illumination("HDRI",h1,false)!=illumination("HDRI + clouds",h2,false))
                throw new AssertionError("HDRI precedence");
            System.out.println("PASS atmosphere");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
