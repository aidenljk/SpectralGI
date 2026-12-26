package dev.spectralgi;

import dev.spectralgi.api.GraphicsProgram;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** A water sheet behind the sensor, one in the field, and one seen only
 * by the pixel filter. Keep launch decisions independent of the sample. */
public final class ReconSupportTest {
    private static final int W=160,H=96,N=W*H;
    private static final int PASSES=Integer.getInteger("passes",8);
    private static final boolean PACK=Boolean.getBoolean("pack");
    private static final boolean CULL=!"0".equals(System.getenv("SPECTRALGI_RECON_CULL"));
    private static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    private static void sheet(ByteBuffer b,float y,float left,float right,int m) {
        for(int i=0;i<4;i++) b.putFloat(i<2?left:right).putFloat(y).putFloat(i==1||i==2?40:-40)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(m);
    }

    static double measure(String tag,float y,float left,boolean possible,String code) throws IOException {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,-1));
        var quads=bytes(200);
        sheet(quads,-1,-40,40,0);
        if(y!=0) sheet(quads,y,left,40,3);
        NativeBridge.offlineSection(0,0,0,quads.flip(),quads.limit()/100);
        float[] c=new float[32];
        c[1]=4; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.5f; c[13]=(float)W/H; c[15]=1; c[17]=1; c[18]=-1; c[23]=200; c[27]=1;
        if(!code.isEmpty()) c=GraphicsProgram.compile("spectralgi 1\n"+code).apply(c);
        OfflineSettings options=OfflineSettings.photo();
        options.strict=options.waterDispersion=options.dispersion=options.adaptive=true;
        options.volumes=options.adaptiveMerging=false;
        options.filterRadius=1.5f;
        options.adaptiveForce=5;
        options.clampRadiance=0;
        options.samples=PASSES;
        options.seed=926422;
        long before=System.nanoTime();
        NativeBridge.offlineBegin(W,H,options.toNative(0),c,null,true);
        double setup=(System.nanoTime()-before)*1e-9;
        var film=bytes(16*N);
        double gpu=0;
        for(int i=0;i<PASSES;i++) gpu+=NativeBridge.offlineRender(1,0,0,W,H);
        NativeBridge.offlineRead(film,null,null,null,null);
        String status=NativeBridge.offlineAdaptive();
        boolean skipped=status.contains("no water in primary cone");
        if(skipped!=(CULL && !possible)) throw new AssertionError(tag+" "+status);
        double sum=0;
        for(int i=0;i<N;i++) {
            for(int k=0;k<3;k++) sum+=film.getFloat(i*16+k*4);
            if(film.getFloat(i*16+12)!=PASSES) throw new AssertionError("missing image iteration");
        }
        if(!(sum>0) || !Double.isFinite(sum)) throw new AssertionError("invalid film");
        System.out.printf(Locale.ROOT,"%s setup=%.4f gpu=%.4f skip=%b rgb=%.8f%n",tag,setup,gpu,skipped,sum/(3.*N*PASSES));
        if(Boolean.getBoolean("save")) {
            byte[] data=new byte[film.capacity()];
            film.clear().get(data);
            Files.write(Path.of(tag+".raw"),data);
        }
        return sum;
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            String code=PACK?"key=0\nsky=.75\nwater=0":"";
            double first=measure("dry",0,0,false,code);
            measure("behind",6,-40,false,code);
            measure("beside",1,4,false,code);
            // Horizontal extent at depth 3 is 2.5 blocks excluding the pixel filter.
            measure("edge",1,2.51f,true,code);
            double lake=measure("lake",1,-40,true,code);
            double repeat=measure("repeat",0,0,false,code);
            if(Math.abs(repeat/first-1)>.0001) throw new AssertionError("dry reuse");
            if(PACK) {
                double dim=measure("dim",1,-40,true,"key=0\nsky=.375\nwater=0");
                if(Math.abs(dim/lake-.5)>.003) throw new AssertionError("frozen pack expressions");
                if(Boolean.getBoolean("switchMask")) {
                    measure("other",1,-40,true,"key=0\nsky=.75\npost=value");
                    if(Boolean.getBoolean("switchTransport")) {
                        // A second transport mask must use the general bank, then
                        // the first mask must return safely to its pinned program.
                        double different=measure("generic",1,-40,true,"key=0\nsky=.1875\nwater=0\nalbedo=value");
                        if(Math.abs(different/lake-.25)>.003) throw new AssertionError("second transport mask");
                    }
                    double again=measure("again",1,-40,true,code);
                    if(Math.abs(again/lake-1)>.0002) throw new AssertionError("incorrect bank on reuse");
                }
            }
            System.out.println("PASS dry, behind, beside, filtered edge, lake, reuse");
        } finally { NativeBridge.offlineClose(); }
    }
}
