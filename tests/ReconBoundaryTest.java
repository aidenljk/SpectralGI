package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** The left water surface is 3/8 block higher than its neighbour.
 * Its black floor and wall hide the white emitter in the right basin.
 * Moving the eye back should not let a wavelength cross the partition.
 * Both halves are water, and both faces fall in the old distance window. */
public final class ReconBoundaryTest {
    private static final int W=160,H=48,N=W*H;
    private static final int LAMP=5|(1<<18)|(2<<19);
    private static final int PASSES=Integer.getInteger("passes",96);
    private static ByteBuffer bytes(int n){return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    private static void sheet(ByteBuffer q,float x0,float y0,float x1,float y1,int material) {
        for(int i=0;i<4;i++) q.putFloat(i<2?x0:x1).putFloat(i<2?y0:y1).putFloat(i==1||i==2?16:-16)
                .putFloat(.5f).putFloat(.5f).putInt(material==0?0xff000000:-1);
        q.putInt(material);
    }

    private static void measure(float distance,int seed) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,0xff000000));
        var q=bytes(500);
        sheet(q,-16,1,0,1,3);
        sheet(q,0,.625f,16,.625f,3);
        sheet(q,-16,.65f,0,.65f,0);
        sheet(q,0,.65f,0,1,0);
        sheet(q,1,-3.375f,16,-3.375f,LAMP);
        NativeBridge.offlineSection(0,0,0,q.flip(),5);
        float[] c=new float[32];
        c[0]=-.8f*distance; c[1]=1+.6f*distance;
        c[3]=.8f; c[4]=-.6f; c[6]=.6f; c[7]=.8f; c[11]=-1;
        c[13]=(float)W/H; c[12]=.18f/(distance*c[13]); c[15]=1; c[18]=-1; c[23]=2048; c[27]=1;
        OfflineSettings opt=OfflineSettings.photo();
        opt.strict=opt.dispersion=opt.waterDispersion=opt.adaptive=true;
        opt.volumes=opt.adaptiveMerging=false;
        opt.adaptiveForce=5; opt.clampRadiance=0;
        opt.filterRadius=.5f; opt.samples=PASSES; opt.seed=seed;
        NativeBridge.offlineBegin(W,H,opt.toNative(0),c,null,true);
        var film=bytes(16*N);
        double gpu=0;
        for(int i=0;i<PASSES;i++)gpu+=NativeBridge.offlineRender(1,0,0,W,H);
        if(!Boolean.getBoolean("reportOnly") && !NativeBridge.offlineAdaptive().contains("wavelength reconnection in "))
            throw new AssertionError("probe did not exercise reconnection");
        NativeBridge.offlineRead(film,null,null,null,null);
        double[] profile=new double[W];
        for(int i=0;i<N;i++) {
            if(film.getFloat(i*16+12)!=PASSES)throw new AssertionError("sample count");
            double y=.2126*film.getFloat(i*16)+.7152*film.getFloat(i*16+4)+.0722*film.getFloat(i*16+8);
            profile[i%W]+=y/(PASSES*H);
        }
        double black=0,white=0,base=0;
        for(int j=3;j<19;j++){
            black+=profile[W/2-1-j]/16;
            white+=profile[W/2+j]/16;
            base+=profile[W/2+j+34]/16;
        }
        System.out.printf(Locale.ROOT,"BOUNDARY %.1fm %d dark %.7f bright %.7f base %.7f leakage %.6f loss %.5f gpu %.2f%n",
                distance,seed,black,white,base,black/base,1-white/base,gpu);
        if(!Boolean.getBoolean("reportOnly") && !(base>.001 && Double.isFinite(base) &&
                Math.abs(black/base)<.002 && Math.abs(1-white/base)<.06))
            throw new AssertionError("reconstructed a path through the opaque step");
    }
    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            for(int i=0;i<Integer.getInteger("seeds",1);i++) {
                measure(64,5007+i*307);
                measure(900,5007+i*307);
            }
            if(!Boolean.getBoolean("reportOnly")) System.out.println("PASS separated water basins at 64 and 900 blocks");
        } finally { NativeBridge.offlineClose(); }
    }
}
