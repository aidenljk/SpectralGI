import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.concurrent.FutureTask;

/** Two renderers with identical output dimensions must not share
 * reconstruction history, the current feature or its lifetime. */
public final class RrIsolationTest {
    static final int W=960,H=540,QUALITY=2;
    static ByteBuffer floats(int count) {
        return ByteBuffer.allocateDirect(count*4).order(ByteOrder.nativeOrder());
    }
    static float[] camera() {
        float[] c=new float[32];
        c[1]=2; c[5]=1; c[6]=1; c[10]=1; c[12]=.6f; c[13]=16.f/9;
        c[15]=1; c[17]=1; c[18]=16; c[23]=100; c[27]=1;
        return GraphicsProgram.compile("spectralgi 1\nkey=0\nsky=vec3(.5,.2,.07)").apply(c);
    }
    static int[] start() {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,floats(1).putInt(0,-1));
        int[] size=NativeBridge.dlss(W,H,QUALITY);
        if(size==null) throw new AssertionError(NativeBridge.dlssStatus());
        return size;
    }
    static void check(String what,ByteBuffer data,int components,boolean warm) {
        double r=0,g=0,b=0;
        for(int y=H/4;y<3*H/4;y++) for(int x=W/4;x<3*W/4;x++) {
            int k=4*components*(y*W+x);
            r+=data.getFloat(k); g+=data.getFloat(k+4); b+=data.getFloat(k+8);
        }
        int n=W*H/4;
        System.out.printf(Locale.ROOT,"%s rgb %.5f %.5f %.5f%n",what,r/n,g/n,b/n);
        if(!(g/n>.04 && g/n<.45 && (warm?r>2*b && r/n>.2:b>2*r && b/n>.2)))
            throw new AssertionError("Invalid colour or history from another renderer");
    }
    static void live(int[] size,String name) {
        float[] c=camera();
        for(int i=0;i<6;i++) {
            NativeBridge.render(0,size[0],size[1],c,9,3,0);
            if(!NativeBridge.dlssActive()) throw new AssertionError(name+" "+NativeBridge.dlssStatus());
        }
        var scene=floats(W*H*3);
        NativeBridge.readReconstructed(scene,W,H);
        check(name,scene,3,true);
    }

    static final class Cinema {
        final int w,h;
        final ByteBuffer rgb,albedo,specular,normal,depth,motion,output;

        Cinema(int[] size) {
            w=size[0]; h=size[1];
            int n=w*h;
            rgb=floats(4*n); albedo=floats(4*n); specular=floats(4*n);
            normal=floats(4*n); depth=floats(n); motion=floats(2*n); output=floats(4*W*H);
            for(int i=0;i<n;i++) {
                int at=i*16;
                rgb.putFloat(at,.06f).putFloat(at+4,.18f).putFloat(at+8,.54f).putFloat(at+12,1);
                for(int j=0;j<3;j++) albedo.putFloat(at+4*j,.5f);
                depth.putFloat(i*4,5);
                normal.putFloat(at+8,-1).putFloat(at+12,.8f);
            }
        }
        void draw(String name,boolean reset) {
            float[] c=camera();
            for(int i=0;i<4;i++)
                NativeBridge.rrDenoise(w,h,W,H,QUALITY,rgb,albedo,specular,normal,depth,motion,
                        0,0,c,40,1,reset && i==0,output);
            check(name,output,4,false);
        }
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            int[] size=start();
            live(size,"live first");
            var cinema=new Cinema(size);
            cinema.draw("cinema first",true);
            NativeBridge.offlineClose();
            live(size,"live after cinema close");
            cinema.draw("cinema reopened",true);
            NativeBridge.dlss(0,0,QUALITY);
            if(NativeBridge.dlssActive()) throw new AssertionError("live feature still enabled");
            cinema.draw("cinema after live disable",false);
            size=start();
            live(size,"live reopened");
            // Separate locks in the JNI host deliberately permit these
            // jobs to overlap. NGX itself has a narrower critical section.
            var overlap=new FutureTask<Void>(() -> {
                cinema.draw("cinema worker",false);
                return null;
            });
            new Thread(overlap,"SpectralGI cinema test").start();
            try { live(size,"live concurrent"); }
            finally { overlap.get(); }
            NativeBridge.close();
            cinema.draw("cinema after live close",false);
            System.out.println("PASS independent Ray Reconstruction lifetime");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
