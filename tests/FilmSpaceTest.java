package dev.spectralgi;

import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

public final class FilmSpaceTest {
    static final int W=96, H=64, N=W*H;
    static void check(boolean ok) { if(!ok) throw new AssertionError(); }
    static void reject(ByteBuffer b, int channels) {
        try { FilmSpace.OBSERVER.encode(b,channels); throw new AssertionError(); }
        catch(IllegalArgumentException expected) {}
    }
    static void bounds() {
        var b=ByteBuffer.allocateDirect(40).order(ByteOrder.nativeOrder());
        b.putInt(0,-1).putInt(36,-2).position(4).limit(36);
        b.putFloat(4,-.1f).putFloat(8,.6f).putFloat(12,.64f).putFloat(16,-2);
        b.putFloat(20,.7f).putFloat(24,.4f).putFloat(28,.3f).putFloat(32,-3);
        for (var space:FilmSpace.values()) {
            space.encode(b,4);
            if(space!=FilmSpace.RGB)check(b.getFloat(4)>0);
            space.decode(b,4);
            check(Math.abs(b.getFloat(4)+.1f)<1e-5f && Math.abs(b.getFloat(28)-.3f)<1e-5f);
            check(b.getFloat(16)==-2 && b.getFloat(32)==-3 && b.position()==4 && b.limit()==36);
        }
        reject(b.asReadOnlyBuffer().order(ByteOrder.nativeOrder()),4);
        reject(b,5);
        reject(b,3);
        reject(b.limit(33).position(1),4);
        check(b.clear().getInt(0)==-1 && b.getInt(36)==-2);
    }

    static void film(boolean custom) {
        float[] camera = custom ? GraphicsProgram.compile("spectralgi 1\nsensor=vec3(.25,0,0)\n"
                + "post=vec3(-value.y,-tap(uv).y,.38*value.x)").apply(new float[32]) : new float[32];
        FilmSpace space=custom ? FilmSpace.SENSOR : FilmSpace.OBSERVER;
        float[] rgb=new float[3*N], a=new float[3*N], n=new float[3*N], m=new float[4*N];
        float[] signal=custom ? new float[]{.6724f,-.2555f,.0153f} : new float[]{-.11f,.49f,.72f};
        for(int i=0;i<N;++i) {
            System.arraycopy(signal,0,rgb,3*i,3);
            n[3*i+2]=1;
            m[4*i]=i%W+.5f; m[4*i+1]=i/W+.5f; m[4*i+2]=2; m[4*i+3]=1;
        }
        Arrays.fill(a,.6f);
        check(FilmSpace.temporal(camera,a,W,H,null)==(custom ? FilmSpace.SENSOR : FilmSpace.RGB));
        check(FilmSpace.temporal(camera,rgb,W,H,null)==space);
        check(FilmSpace.temporal(camera,a,W,H,space)==space);
        float[] src=rgb.clone();
        FilmFrame frame=new FilmFrame(W,H,1,rgb,a,n,m,.5f,.5f,camera,null);
        for(int scale:new int[]{1,2}) {
            float[] output=null;
            for(int i=0;i<5;++i)
                output=scale==1 ? NativeDenoise.temporal(W,H,rgb,a,n,m,output,space) : frame.upscale(rgb,i==0);
            check(Arrays.equals(src,rgb));
            double error=0, signed=0;
            for(int i=0;i<output.length;++i) {
                error+=Math.abs(output[i]-signal[i%3]);
                if(i%3==(custom?1:0))signed+=output[i];
            }
            error/=output.length;
            signed*=3./output.length;
            System.out.printf(Locale.ROOT,"%s x%d error %.6f signed mean %.6f%n",space,scale,error,signed);
            check(error<.03 && signed<-.06);
            if(custom) {
                float[] display=frame.develop(output,W*scale,H*scale,1,false);
                check(display[0]>.12f && Math.abs(display[0]-display[1])<1e-4f);
            }
        }
    }

    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            bounds();
            film(false);
            film(true);
            System.out.println("PASS signed temporal, upscaling, nonlocal grading and direct buffer boundaries");
        } finally { NativeBridge.offlineClose(); }
    }
}
