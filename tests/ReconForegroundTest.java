package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** Move the captured edge across a pool. Subtract the same shot with
 * the emitter switched off so the sky, cloud source and Fresnel image
 * cancel. A fully faded primary must never expose its submerged lamp. */
public final class ReconForegroundTest {
    private static final int W=80,H=48, N=W*H;
    private static final int PASSES=Integer.getInteger("passes",12);
    private static final int LAMP=5|(1<<18)|(16<<19);
    private static final ByteBuffer FILM=bytes(16*N);
    private static double milliseconds;
    private static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    private static void sheet(ByteBuffer q,float y,int material,int colour) {
        for(int i=0;i<4;i++) q.putFloat(i<2?0:16).putFloat(y).putFloat(i==1||i==2?16:0)
                .putFloat(.5f).putFloat(.5f).putInt(colour);
        q.putInt(material);
    }
    private static float[] camera(int range,boolean clouds) {
        // Eye (-392,84,8) -> water (8,4,8), 400 metres horizontally.
        float[] c=new float[32];
        c[0]=-392; c[1]=84; c[2]=8;
        c[3]=(float)(5/Math.sqrt(26)); c[4]=-c[3]/5;
        c[8]=1; c[9]=-c[4]; c[10]=c[3];
        c[12]=.00035f; c[13]=(float)W/H; c[18]=-1; c[23]=1024; c[27]=1;
        Environment env=Environment.from(c).sun(.8f,.6f,0,1,0).sky(true,2.2f)
                .clouds(clouds,1,32,24,1).night(0,0).aerialPerspective(false);
        if(range>0) {
            float[] radii=new float[24];
            Arrays.fill(radii,range);
            env.landscape(radii);
        }
        if(clouds) return GraphicsProgram.compile("spectralgi 1\ncloud=1").apply(env.snapshot());
        return env.snapshot();
    }
    private static double luminance(boolean water,int range,boolean clouds,boolean lit) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,-1));
        ByteBuffer q=bytes(200);
        if(water) sheet(q,4,3,-1);
        sheet(q,water?1:4,LAMP,lit?-1:0xff000000);
        NativeBridge.offlineSection(0,0,0,q.flip(),water?2:1);
        OfflineSettings opt=OfflineSettings.photo();
        opt.strict=opt.dispersion=opt.waterDispersion=true;
        opt.adaptive=!Boolean.getBoolean("path");
        opt.adaptiveMerging=opt.volumes=false;
        opt.adaptiveForce=5;
        opt.filterRadius=.5f; opt.clampRadiance=0;
        opt.samples=PASSES; opt.seed=31193;
        NativeBridge.offlineBegin(W,H,opt.toNative(0),camera(range,clouds),null,true);
        int count=0,calls=0;
        do {
            milliseconds+=NativeBridge.offlineRender(1,0,0,W,H);
            count=NativeBridge.offlinePasses();
            if(++calls>PASSES+100) throw new AssertionError("No convergence");
        } while(count<PASSES);
        NativeBridge.offlineRead(FILM.clear(),null,null,null,null);
        if(lit && !clouds && water && range==0 && opt.adaptive) {
            String status=NativeBridge.offlineAdaptive();
            System.out.println(status);
            if(!Boolean.getBoolean("control") && !status.contains("wavelength reconnection in "))
                throw new AssertionError("Expected active wavelength reconnection");
        }
        double total=0;
        for(int i=0;i<N;i++) {
            int j=16*i;
            if(FILM.getFloat(j+12)!=count) throw new AssertionError("sample count");
            total+=.2126*FILM.getFloat(j)+.7152*FILM.getFloat(j+4)+.0722*FILM.getFloat(j+8);
        }
        return total/(count*N);
    }
    private static double lamp(boolean water,int range,boolean cloud) {
        return luminance(water,range,cloud,true)-luminance(water,range,cloud,false);
    }
    private static void check(boolean ok,String message) {
        if(!ok && !Boolean.getBoolean("reportOnly")) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            double open=lamp(true,0,false);
            double partial=lamp(true,440,false)/open;
            double full=lamp(true,390,false)/open;
            double t=(400.0/440-.82)/.18;
            double expected=1-t*t*(3-2*t);
            System.out.printf(Locale.ROOT,"FOREGROUND lamp=%.6g partial=%.7f expected=%.7f hidden=%.8g gpuMs=%.2f%n",
                    open,partial,expected,full,milliseconds);
            check(open>.01 && Math.abs(partial-expected)<.025 && Math.abs(full)<.002,
                    "camera aperture lost at a water reconnection");
            if(Boolean.getBoolean("cloud")) {
                // The cloud transmission is grey. A direct lamp on the same
                // entrance plane measures it without any submerged path.
                double ratio=lamp(true,0,true)/open;
                double reference=lamp(false,0,true)/lamp(false,0,false);
                System.out.printf(Locale.ROOT,"CLOUD water=%.7f direct=%.7f gpuMs=%.2f%n",
                        ratio,reference,milliseconds);
                check(reference>=0 && reference<.98 && Math.abs(ratio-reference)<.025,
                        "cloud transfer at the water entrance");
            }
        } finally { NativeBridge.offlineClose(); }
        if(!Boolean.getBoolean("reportOnly"))
            System.out.println("PASS camera foreground on reconnected wavelength paths");
    }
}
