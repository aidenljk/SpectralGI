import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.*;
import java.util.Locale;

/** Freeze a storm and one splash in a pool, then replay through both transport implementations. */
public final class WaterFieldTest {
    static final int W=96,H=64,N=W*H;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void sheet(ByteBuffer q,float y,int m) {
        for(int i=0;i<4;++i) q.putFloat(i<2?-20:20).putFloat(y).putFloat(i==0||i==3?-20:20)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(m);
    }
    static float[] run(float[] camera,boolean cpu,int samples) throws Exception {
        float[] cfg={0,3,1,1,0,8,1,1,0,1,0,0,1,0,.012f,.5f,0,7,0,.05f,.75f,.3f,0};
        cfg[1]=Integer.getInteger("rr",3);
        cfg[17]=Integer.getInteger("seed",7);
        cfg[18]=Integer.getInteger("mode",0);
        if (Integer.getInteger("only",0)>0) {
            cfg[9]=0;
            cfg[16]=-Integer.getInteger("only",0);
        }
        if (Boolean.getBoolean("noDispersion")) cfg[7]=0;
        if (Boolean.getBoolean("volumes")) cfg[8]=1;
        NativeBridge.offlineBegin(W,H,cfg,camera,null,true);
        ByteBuffer film=buffer(16*N);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,samples);
            NativeBridge.offlineCpuStart(8);
            long end=System.nanoTime()+60_000_000_000L;
            try { while (NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<end) Thread.sleep(10); }
            finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            int batch=cfg[18]>=2?1:16;
            for(int i=0;i<samples;i+=batch) NativeBridge.offlineRender(Math.min(batch,samples-i),0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        var f=film.asFloatBuffer();
        float[] image=new float[N];
        for(int i=0;i<N;i++) {
            if (f.get(4*i+3)!=samples) throw new AssertionError("Incomplete film");
            image[i]=f.get(4*i+1)/samples;
            if(!Float.isFinite(image[i])) throw new AssertionError("Nonfinite film");
        }
        double max=0, sq=0;
        for(float v:image) { max=Math.max(max,v); sq+=v*v; }
        System.out.printf(Locale.ROOT,"%s %d spp avg %.6f peak %.3f RMS %.4f%n",cpu?"CPU":"GPU",samples,sum(image)/N,max,Math.sqrt(sq/N));
        return image;
    }
    static double sum(float[] v) { double s=0; for(float x:v)s+=x; return s; }
    static double difference(float[] a,float[] b) {
        double s=0; for(int i=0;i<N;i++) s+=Math.abs(a[i]-b[i]); return s/sum(a);
    }
    // An inverse aiming through the interface can easily have a PDF above
    // 1e5/sr. Killing such paths by their small post-sample throughput
    // produces rare extreme splats despite an apparently reasonable mean.
    static void guidedSun(float[] camera) throws Exception {
        float[] flat=camera.clone();
        flat[18]=-1;
        System.setProperty("mode","0");
        double ref=sum(run(flat,false,2048))/N;
        System.setProperty("mode","2");
        double y=0,sq=0;
        int runs=6;
        for(int i=0;i<runs;i++) {
            System.setProperty("seed",""+(7+101*(30+i)));
            float[] film=run(flat,false,768);
            y+=sum(film)/(N*runs);
            for(float c:film) sq+=c*c/(N*runs);
        }
        double ratio=y/ref,cv=Math.sqrt(Math.max(0,sq-y*y))/y;
        System.out.printf(Locale.ROOT,"Solar caustic BDPT / PT %.6f, coefficient of variation %.6f%n",ratio,cv);
        if(!(ref>.3 && Math.abs(ratio-1)<.009 && cv<.125))
            throw new AssertionError("Guided solar transport or roulette");
        System.out.println("PASS solar estimator");
    }

    static void whitecaps(float[] c) throws Exception {
        var e=Environment.from(c).wind(.42f,22).waves(true,1.25f).cascades(false).waveSpectrum(true);
        float[] clear=e.snapshot(), foam=e.whitecaps(1).snapshot();
        float[] before=run(clear,false,64);
        float[] after=run(foam,false,64);
        float[] forward=foam.clone();
        forward[18]+=.5f;
        run(forward,false,1);
        double repeat=difference(after,run(foam,false,64));
        double restored=difference(before,run(clear,false,64));
        double change=difference(before,after);
        var gpu=run(foam,false,Integer.getInteger("gpu",512));
        var cpu=run(foam,true,Integer.getInteger("cpu",128));
        double ratio=sum(cpu)/sum(gpu);
        System.out.printf(Locale.ROOT,"foam %.6f replay %.7f restored %.7f CPU/GPU %.6f%n",change,repeat,restored,ratio);
        if (!(repeat==0 && restored==0 && change>.002 && Math.abs(ratio-1)<.035))
            throw new AssertionError("Breaking wave transport or invalidation");
        System.out.println("PASS whitecap transport, replay and opt out");
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,buffer(4).putInt(0xffa0a0a0).flip());
            ByteBuffer q=buffer(200);
            sheet(q,0,0); sheet(q,2,3);
            NativeBridge.offlineSection(0,0,0,q.flip(),2);
            float[] c=new float[32];
            c[1]=3.3f; c[4]=-.6f; c[5]=.8f; c[6]=-1; c[10]=.8f; c[11]=.6f;
            c[12]=.52f; c[13]=(float)W/H; c[14]=.6f; c[15]=.8f; c[17]=1; c[18]=17; c[23]=64;
            boolean regression=Boolean.getBoolean("solarRegression");
            if(!regression && !Boolean.getBoolean("sun")) {
                // A smooth environment isolates CPU/GPU wave agreement from rare direct solar caustics.
                c[14]=0; c[15]=-1; c[29]=1;
                NativeBridge.offlineHdri(4,1,new float[]{1,1,1, .25f,.25f,.25f, 1,1,1, .1f,.1f,.1f});
            }
            if(Boolean.getBoolean("whitecaps")) { whitecaps(c); return; }
            var e=Environment.from(c).wind(.3f,9).waves(true,1.2f);
            var dry=e.snapshot();
            if(regression) { guidedSun(dry); return; }
            var wet=e.weather(1,1,0,1).snapshot();
            var splash=e.impact(0,2,1.4f,.42f,2.2f).snapshot();
            if(Boolean.getBoolean("dry")) splash=dry;
            if(Boolean.getBoolean("flat")) { splash=dry.clone(); splash[18]=-1; }
            int trials=Integer.getInteger("trials",0);
            if (trials>0) {
                if(trials==1) throw new IllegalArgumentException("At least two trials for standard error");
                int first=Integer.getInteger("first",0);
                double mean=0, variance=0, rms=0;
                int count=Integer.getInteger("spp",256);
                boolean processor=Boolean.getBoolean("processor");
                run(splash,processor,8);
                long clock=System.nanoTime();
                for(int i=0;i<trials;i++) {
                    System.setProperty("seed",""+(7+101*(first+i)));
                    var pixels=run(splash,processor,count);
                    double v=sum(pixels)/N;
                    double step=(v-mean)/(i+1);
                    mean+=step;
                    variance+=step*(v-mean)*(i+1);
                    for(float val:pixels) rms+=val*val/N;
                }
                System.out.printf(Locale.ROOT,"%d seeds x %d spp avg %.7f stderr %.6f RMS %.4f elapsed %.3fs%n",
                    trials,count,mean,Math.sqrt(variance/(trials*(trials-1))),Math.sqrt(rms/trials),(System.nanoTime()-clock)*1.e-9);
                return;
            }
            var water=run(splash,false,64);
            double repeat=difference(water,run(splash,false,64));
            var rain=run(wet,false,64);
            double wake=difference(water,rain), drops=difference(rain,run(dry,false,64));
            var cpu=run(splash,true,Integer.getInteger("cpu",Boolean.getBoolean("sun")?1024:96));
            var gpu=run(splash,false,Integer.getInteger("gpu",Boolean.getBoolean("sun")?4096:512));
            double ratio=sum(cpu)/sum(gpu);
            System.out.printf(Locale.ROOT,"repeat %.6f rain %.6f wake %.6f CPU / GPU %.5f%n",repeat,drops,wake,ratio);
            if (!(repeat==0 && drops>.001 && wake>.0001 && Math.abs(1-ratio)<.035))
                throw new AssertionError("Water transport disagreement");
            System.out.println("PASS water field transport");
        } finally { NativeBridge.offlineClose(); }
    }
}
