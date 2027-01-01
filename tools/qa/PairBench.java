package dev.spectralgi;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.nio.channels.FileChannel;
import static dev.spectralgi.NativeBridge.*;

/** Measure signed transport before denoising, with the same job budget as the batch queue. */
public final class PairBench {
    static final int W=Integer.getInteger("w",480),H=Integer.getInteger("h",270);
    static final String keys=System.getProperty("seeds","4093,42,1009,7");
    static final int budget=Integer.getInteger("ms",0);
    static final int passes=Integer.getInteger("n",budget>0?100000:24);
    static final int force=Integer.getInteger("force",0);
    static final String mode=System.getProperty("mode","ADAPTIVE");
    static final ByteBuffer film=ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(W,H),16))
            .order(ByteOrder.LITTLE_ENDIAN);

    static void trial(SceneSnapshot scene, int seed,boolean warm)throws Exception{
        Properties p=new Properties();
        p.setProperty("mode",mode);
        p.setProperty("adaptiveForce",""+force);
        p.setProperty("adaptiveMerging","true");
        p.setProperty("strict","true");
        p.setProperty("volumes","true");
        p.setProperty("dispersion","true");
        p.setProperty("waterDispersion","false");
        p.setProperty("manifold","false");
        p.setProperty("seed",""+seed);
        p.setProperty("timeLimit",""+((budget+999)/1000));
        p.setProperty("samples",budget>0?"0":""+passes);
        p.setProperty("width",""+W);
        p.setProperty("height",""+H);
        for (String k:System.getProperties().stringPropertyNames())
            if(k.startsWith("cfg."))p.setProperty(k.substring(4),System.getProperty(k));
        var s=OfflineSettings.load(p);
        if (warm) {
            System.out.printf("water-dispersion %b reconnect-override %s%n",s.waterDispersion,
                    System.getenv().getOrDefault("SPECTRALGI_RECONNECT","default"));
        }
        float[] options=s.toNative(scene.cameraMedium);
        // The release preceding budget-based calibration accepts a shorter array.
        try {
            var budget=OfflineSettings.class.getDeclaredMethod("withBudget",float[].class);
            options=(float[])budget.invoke(s,(Object)options);
        } catch(NoSuchMethodException legacy) {
            if(!Boolean.getBoolean("legacy")) throw legacy;
        }
        long start=System.nanoTime();
        offlineBegin(W,H,options,scene.camera,null,true);
        long a=System.nanoTime();
        System.out.printf("setup %.4f ms warmup=%b seed=%d array=%d%n",(a-start)*1e-6,warm,seed,options.length);
        double gpu=0,first=0;
        int completed=0,n=0;
        int batch=Integer.getInteger("batch",1);
        for (;n<(warm?2:passes);){
            int step=warm?1:Math.min(batch,passes-n);
            gpu+=offlineRender(step,0,0,W,H);
            n+=step;
            completed=s.adaptive?offlinePasses():n;
            if(completed>0) {
                if(first==0) first=(System.nanoTime()-a)*1e-6;
                if(!warm && budget>0 && completed>=2 && (System.nanoTime()-a)*1e-6>=budget)break;
            }
        }
        long end=System.nanoTime();
        if(warm)return;
        if(completed==0)throw new IllegalStateException("zero iterations");
        offlineRead(film.clear(),null,null,null,null);
        float low=Float.MAX_VALUE,high=0;
        var f=film.clear().asFloatBuffer();
        for(int i=3;i<f.limit();i+=4){
            float k=f.get(i);
            if(!(k>0))throw new IllegalStateException("bad count "+k);
            low=Math.min(low,k);
            high=Math.max(high,k);
        }
        if(low!=completed || high!=completed)throw new AssertionError("got "+low+".."+high+" expected "+completed);
        try(var sink=FileChannel.open(Path.of(seed+".rgba"),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
            while(film.remaining()>0)sink.write(film);
        }
        System.out.printf("trial %d %d %d %d %.3f %.3f %.3f %.1f %.1f%n",seed,n,completed,offlineIteration(),(end-a)*1e-6,gpu,first,low,high);
        if(s.adaptive) System.out.println(offlineAdaptive());
    }
    public static void main(String[] args)throws Exception{
        Locale.setDefault(Locale.ROOT);
        if(args.length!=1 || W<=0 || H<=0 || budget<0 || passes<=0 || Integer.getInteger("batch",1)<1)
            throw new IllegalArgumentException("Need a capture, positive dimensions and a valid sample or time budget");
        Set<Integer> seen=new HashSet<>();
        for(String key:keys.split(",",-1)){
            int seed=Integer.parseInt(key);
            if(seed<=0 || seed>0xffffff || !seen.add(seed))
                throw new IllegalArgumentException("Seeds must be distinct positive 24-bit integers");
        }
        var scene=SceneSnapshot.load(Path.of(args[0]));
        loadOffline();
        System.out.printf("benchmark %s %d %d %d %d %d %s %s%n",mode,force,W,H,budget,passes,System.getProperty("code",System.getenv("SPECTRALGI_VOLUME_CONNECTIONS")),Arrays.toString(args));
        try {
            scene.uploadOffline();
            if(mode.equals("ADAPTIVE"))offlineWarmAdaptive(0);
            trial(scene,81331,true);
            for (var key:keys.split(","))trial(scene,Integer.parseInt(key),false);
        } finally {offlineClose();}
    }
}
