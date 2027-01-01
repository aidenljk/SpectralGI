package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/** Animated atlas microbenchmark. Give each pass its own JVM and renderer.
 * Default: active material pool, synchronous render and linear readback.
 * -Ddirect=true measures a plain atlas. -Dsubmit=true times only the call.
 * -Dpadded=true uses sprites in a wider sheet. -Dold=true uses the old
 * packed call. Pixel generation and correctness checks are outside timings.
 */
public final class AtlasTime {
    private static final int W=4096,H=2048;
    private static final boolean DIRECT=Boolean.getBoolean("direct"), SUBMIT=Boolean.getBoolean("submit");
    private static final boolean PADDED=Boolean.getBoolean("padded"), OLD=Boolean.getBoolean("old");
    private static final int ITERATIONS=Integer.getInteger("iterations",80);
    private static final int SEED=2907;
    private static final Random RANDOM=new Random(SEED);
    private static final ByteBuffer[] film=new ByteBuffer[16];
    private static final float[] cam=new float[32];
    private static final ByteBuffer readback=buffer(32*32*16), check=buffer(4<<20);

    private static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    private static void install() {
        for(int i=0;i<film.length;i++) {
            film[i]=buffer(4*(1024+128)*1024);
            var ints=film[i].asIntBuffer();
            while(ints.hasRemaining()) ints.put(RANDOM.nextInt()|0xff000000);
        }
        var atlas=buffer(4*W*H);
        if(DIRECT) NativeBridge.atlas(W,H,atlas);
        else {
            NativeBridge.atlasReserved(W,H,1536,atlas);
            NativeBridge.pbrAtlas(W,H,atlas,atlas);
            NativeBridge.uploadDetail(0,H+512,256,buffer(256*256*12));
        }
        // The floor references every animated slot. Each transfer must
        // reach resident GPU memory before the 32 x 32 frame can finish.
        var floor=buffer(100);
        for(int i=0;i<4;i++) {
            int x=i<2?-1:1, z=i==0 || i==3?-1:1;
            floor.putFloat(8*x).putFloat(0).putFloat(8*z).putFloat(.5f+.5f*x).putFloat(.5f+.5f*z).putInt(-1);
        }
        NativeBridge.section(0,0,0,floor.putInt(0).flip(),1);
        cam[1]=2; cam[4]=-1; cam[6]=1; cam[11]=-1; cam[12]=.7f;
        cam[13]=1; cam[15]=1; cam[17]=1; cam[18]=-1; cam[23]=100;
        draw();
    }

    private static void draw() {
        NativeBridge.render(0,32,32,cam,33,3,0);
        NativeBridge.readLinear(readback.clear());
    }

    private static double sample(int side,int stride,int n,int phase) {
        long start=System.nanoTime();
        for(int k=0;k<n;k++) {
            int x=k%4*side, y=k/4*side;
            var source=film[k+phase*8];
            if(OLD) NativeBridge.atlasRegion(x,y,side,side,source);
            else NativeBridge.atlasFrame(x,y,side,side,stride,source);
        }
        if(!SUBMIT) draw();
        return (System.nanoTime()-start)*1e-6;
    }

    private static void run(int side,int n) {
        int stride=side+(PADDED?128:0);
        double[] samples=new double[ITERATIONS];
        for(int i=0;i<20;i++) sample(side,stride,n,i&1);
        for(int i=0;i<samples.length;i++) samples[i]=sample(side,stride,n,i&1);
        if(SUBMIT) draw();
        for(int k=0;k<n;k++) {
            NativeBridge.copyAlbedo(W,H,k%4*side,k/4*side,side,side,1,check);
            var source=film[k+8*((samples.length-1)&1)];
            for(int y=0;y<side;y++)
                if(check.slice(4*y*side,4*side).mismatch(source.slice(4*y*stride,4*side))!=-1)
                    throw new AssertionError("Lost sprite "+k+" row "+y);
        }
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT,"%d,%d,%.6f,%.6f%n",side,n,samples[samples.length/2],samples[samples.length*95/100]);
    }

    public static void main(String[] args) {
        if(OLD && PADDED) throw new IllegalArgumentException("Packed call needs packed rows");
        if(SUBMIT && !DIRECT) throw new IllegalArgumentException("Resident updates complete on the next draw");
        NativeBridge.load();
        try {
            install();
            System.out.println("size,count,p50_ms,p95_ms");
            for(int side:new int[]{128,512,1024}) for(int n:new int[]{1,4,8}) run(side,n);
        } finally { NativeBridge.close(); }
    }
}
