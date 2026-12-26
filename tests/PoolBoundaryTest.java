package dev.spectralgi;

import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** A small solar reflection either side of the captured landscape edge.
 * Replace water by a perfectly black quad at the same distance to cancel
 * the shared foreground. Including a very bright reflection behind an
 * opaque edge would break the camera walk and its detector replacement. */
public final class PoolBoundaryTest {
    static final int W=48, H=40, N=W*H, BLACK=5|(1<<18);
    static final int PASSES=Integer.getInteger("passes",24);
    private static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    static float[] camera(int range) {
        float[] c=new float[32];
        c[0]=-392; c[1]=84; c[2]=8;
        c[3]=(float)(5/Math.sqrt(26)); c[4]=-c[3]/5;
        c[8]=1; c[9]=-c[4]; c[10]=c[3];
        c[12]=.055f; c[13]=(float)W/H; c[18]=-1; c[23]=1024; c[27]=1;
        Environment env=Environment.from(c).sun(c[3],-c[4],0,1,0).sky(true,2.2f)
                .naturalWater(true).night(0,0).aerialPerspective(false);
        if(range>0) {
            float[] radii=new float[24];
            Arrays.fill(radii,range);
            env.landscape(radii);
        }
        return env.snapshot();
    }
    static double[] shot(int range, boolean water) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,-1));
        ByteBuffer q=bytes(200);
        for(int j=0; j<2; j++) {
            for(int i=0;i<4;i++) q.putFloat(i<2?-24:40).putFloat(4-j).putFloat(i==1||i==2?40:-24)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
            q.putInt(j==0 && water ? 3 : BLACK);
        }
        NativeBridge.offlineSection(0,0,0,q.flip(),2);
        OfflineSettings opt=OfflineSettings.photo();
        opt.strict=true;
        opt.adaptive=opt.adaptiveMerging=opt.volumes=opt.dispersion=opt.waterDispersion=false;
        opt.filterRadius=.5f; opt.clampRadiance=0; opt.samples=PASSES; opt.seed=31193;
        NativeBridge.offlineBegin(W,H,opt.toNative(0),camera(range),null,true);
        for(int i=0;i<PASSES;i++) NativeBridge.offlineRender(1,0,0,W,H);
        var film=bytes(16*N);
        NativeBridge.offlineRead(film,null,null,null,null);
        var f=film.asFloatBuffer();
        double[] y=new double[N];
        for (int i=0;i<N;i++) {
            if(f.get(i*4+3)!=PASSES) throw new AssertionError("partial film");
            y[i]=(.2126*f.get(i*4)+.7152*f.get(i*4+1)+.0722*f.get(i*4+2))/PASSES;
        }
        return y;
    }
    static double reflection(int range) {
        var a=shot(range,true);
        var b=shot(range,false);
        double flux=0;
        for(int i=0;i<N;i++) flux+=Math.abs(a[i]-b[i]);
        return flux;
    }
    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            double full=reflection(0), half=reflection(440), closed=reflection(300);
            System.out.printf(Locale.ROOT,"pool Y %.6g, boundary %.6g, cutoff %.6g%n",full,half/full,closed/full);
            if(!(full>1 && half/full>.35 && half/full<.65 && closed/full<.001))
                throw new AssertionError("Unexpected foreground on the reflected disk");
            System.out.println("PASS pool boundary");
        } finally {
            NativeBridge.offlineClose();
        }
    }
}
