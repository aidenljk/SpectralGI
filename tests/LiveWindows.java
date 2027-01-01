import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;

import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/**
 * Non-overlapping equal GPU-time windows on the live renderer, before temporal
 * reconstruction and tone mapping. Camera and transport settings stay fixed.
 * Full launches only. The final event's duration bounds a window's overshoot.
 * Readback and the double-precision reduction are outside the GPU timer.
 */
public final class LiveWindows {
    static final int W=Integer.getInteger("width",480), H=Integer.getInteger("height",270);
    static final int FLAGS=Integer.getInteger("flags",1807), DEPTH=Integer.getInteger("bounces",5);
    static final int WINDOWS=Integer.getInteger("windows",12), MS=Integer.getInteger("ms",1000);
    static final int SKIP=Integer.getInteger("skip",48);
    static final int N=W*H;

    static long measure(Path file, PrintWriter report, int index, long start) throws Exception {
        var scene=SceneSnapshot.load(file);
        var camera=scene.camera.clone();
        camera[13]=W/(float)H;
        camera[27]=1;
        scene.uploadRealtime();
        ByteBuffer frame=ByteBuffer.allocateDirect(16*N).order(ByteOrder.nativeOrder());
        ByteBuffer mean=ByteBuffer.allocate(12*N).order(ByteOrder.LITTLE_ENDIAN);
        double[] rgb=new double[3*N];
        long first=start;
        for(int k=-1;k<WINDOWS;k++) {
            Arrays.fill(rgb,0);
            double gpu=0,dt=0;
            int count=0;
            while(k<0 ? count<SKIP : gpu<MS) {
                dt=NativeBridge.renderAt(0,W,H,camera,FLAGS,DEPTH,320,scene.cameraMedium);
                if (!(dt>0) || !Double.isFinite(dt)) throw new AssertionError("Missing GPU timing");
                gpu+=dt;
                ++count;
                if(k<0) continue;
                NativeBridge.readLinear(frame);
                for(int p=0,i=0;p<frame.capacity();p+=16,i+=3) {
                    rgb[i]+=frame.getFloat(p);
                    rgb[i+1]+=frame.getFloat(p+4);
                    rgb[i+2]+=frame.getFloat(p+8);
                }
            }
            if(k>=0) {
                if(count<2) throw new IllegalArgumentException("Use a window longer than one frame");
                String name=String.format(Locale.ROOT,"%03d-%03d.f32",index,k);
                mean.clear();
                for(double a:rgb) {
                    float m=(float)(a/count);
                    if(!Float.isFinite(m)) throw new AssertionError("Nonfinite radiance");
                    mean.putFloat(m);
                }
                Files.write(Path.of(name),mean.array(),java.nio.file.StandardOpenOption.CREATE_NEW);
                report.printf(Locale.ROOT,"%d,%d,%d,%d,%d,%d,%d,%d,%d,%.8f,%.8f,%s%n",
                              index,k,W,H,FLAGS,DEPTH,MS,first,count,gpu,dt,name);
                report.flush();
                if(report.checkError()) throw new java.io.IOException("Window log write failed");
            }
            first+=count;
        }
        return first;
    }
    public static void main(String[] args) throws Exception {
        if(!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalArgumentException("Set SPECTRALGI_READ_SAMPLE=1 for pre-history samples");
        if(W<8 || H<8 || (long)W*H>(1<<24) || args.length<1 || WINDOWS<2 || SKIP<1 || MS<1)
            throw new IllegalArgumentException("Invalid dimensions, scenes or budget");
        NativeBridge.load();
        try(var report=new PrintWriter(Files.newBufferedWriter(Path.of("windows.csv"),
                                      java.nio.file.StandardOpenOption.CREATE_NEW))) {
            report.println("scene,window,w,h,flags,depth,targetMs,first,frames,gpuMs,lastMs,file");
            long next = 0;
            for(int i=0;i<args.length;i++) {
                System.out.println("Measuring "+i+" "+args[i]);
                next=measure(Path.of(args[i]),report,i,next);
            }
        } finally { NativeBridge.close(); }
    }
}
