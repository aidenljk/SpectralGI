import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Compare still and turning HDR frames without recording a movie. Rotate
 * about the lens centre so the previous direction needs no depth test.
 * Scene motion, reprojection filtering and noise all affect these numbers.
 */
public final class LiveStability {
    private final int width, height;
    private final float[] camera;
    private final ByteBuffer buffer;
    private final int[] size;
    private final float gain;
    private final int medium;
    private static final int FLAGS = 15 | NativeBridge.SPECTRAL_WALK | NativeBridge.SPECTRAL_BALANCED;

    private LiveStability(SceneSnapshot scene, int width, int mode) {
        this.width = width;
        height = width * 9 / 16;
        camera = scene.camera.clone();
        camera[13] = (float)width / height;
        gain = camera[27] = scene.exposure;
        if (!(gain > 0 && Float.isFinite(gain))) throw new IllegalArgumentException("Need a measured exposure");
        medium = scene.cameraMedium;
        buffer = ByteBuffer.allocateDirect(12 * width * height).order(ByteOrder.nativeOrder());
        size = mode < 0 ? new int[]{width, height} : NativeBridge.dlss(width, height, mode);
        if (size == null) throw new IllegalStateException("Requested reconstruction unavailable");
    }

    private static final class Change {
        final long[] histogram = new long[8192];
        double sum, square;
        long count, jumps, bright;
        void add(double a, double b) {
            double change = Math.abs(a-b);
            sum += change;
            square += change * change;
            ++count;
            ++histogram[Math.min(histogram.length-1,(int)(change*1024))];
            if (change > 1) {
                ++jumps;
                if (Math.max(a,b) > 0) ++bright;
            }
        }
        double percentile(double fraction) {
            long total = 0;
            for (int j=0; j<histogram.length; ++j) {
                total += histogram[j];
                if (total >= fraction*count) return (j+.5)/1024;
            }
            throw new AssertionError();
        }
        void report(String name) {
            if (count == 0) throw new AssertionError("No overlapping pixels");
            System.out.printf(Locale.ROOT, "%s mean %.6f rms %.6f p95 %.5f p999 %.5f jumps %.1f bright %.1f per million%n",
                    name, sum/count, Math.sqrt(square/count), percentile(.95), percentile(.999),
                    1.e6*jumps/count, 1.e6*bright/count);
        }
    }

    private void rotate(float[] out, double radians) {
        double s = Math.sin(radians), c = Math.cos(radians);
        for (int axis=3; axis<12; axis+=3) {
            out[axis] = (float)(c*camera[axis] + s*camera[axis+2]);
            out[axis+2] = (float)(c*camera[axis+2] - s*camera[axis]);
        }
    }

    private void read(float[] pixels) {
        NativeBridge.readReconstructed(buffer.clear(),width,height);
        for (int i=0; i<pixels.length; ++i) {
            double y = .2126*buffer.getFloat(i*12) + .7152*buffer.getFloat(i*12+4) + .0722*buffer.getFloat(i*12+8);
            if (!Double.isFinite(y)) throw new AssertionError("Non-finite radiance");
            // Log stops with a small floor so fluctuations around black stay bounded.
            pixels[i] = (float)(Math.log(.02 + gain*Math.max(y,0))/Math.log(2));
        }
    }

    private static double dot(float[] basis, int i, double x, double y, double z) {
        return x*basis[i] + y*basis[i+1] + z*basis[i+2];
    }

    private void compare(Change stats, float[] view, float[] previous, float[] current, float[] last, boolean turning) {
        double slope = 2.*camera[12]/height;
        for (int y=2; y<height-2; y+=2) {
            double v = (y+.5-height*.5)*slope;
            for (int x=2; x<width-2; x+=2) {
                int idx = y*width+x;
                if (!turning) {
                    stats.add(current[idx],last[idx]);
                    continue;
                }
                double u = (x+.5-width*.5)*slope;
                double dx = view[3]+view[6]*u+view[9]*v;
                double dy = view[4]+view[7]*u+view[10]*v;
                double dz = view[5]+view[8]*u+view[11]*v;
                double z = dot(previous,3,dx,dy,dz);
                if (z <= 0) continue;
                double px = (width-1)*.5+dot(previous,6,dx,dy,dz)/(slope*z);
                double py = (height-1)*.5+dot(previous,9,dx,dy,dz)/(slope*z);
                if (px<1 || py<1 || px>=width-2 || py>=height-2) continue;
                int j = (int)py*width+(int)px;
                double tx = px-(int)px, ty = py-(int)py;
                double a = last[j]+tx*(last[j+1]-last[j]);
                double b = last[j+width]+tx*(last[j+width+1]-last[j+width]);
                stats.add(current[idx],a+ty*(b-a));
            }
        }
    }

    private void measure(int frames) {
        float[] view = camera.clone(), previous = camera.clone();
        float[] current = new float[width*height], last = new float[width*height];
        var still = new Change();
        var turn = new Change();
        for (int frame = -96; frame <= frames*2; ++frame) {
            boolean moving = frame > frames;
            if (moving) rotate(view,.125*Math.sin(2*Math.PI*(frame-frames)/frames));
            NativeBridge.renderAt(0,size[0],size[1],view,FLAGS,12,320,medium);
            if (frame<0) continue;
            read(current);
            if (frame>0) compare(moving ? turn : still,view,previous,current,last,moving);
            var swap = previous;
            previous = view;
            view = swap;
            swap = last;
            last = current;
            current = swap;
        }
        System.out.printf(Locale.ROOT,"%d x %d -> %d x %d, %d lights, gain %.4f%n",
                size[0],size[1],width,height,NativeBridge.lightCount(),gain);
        still.report("Still");
        turn.report("Turn");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected one .sgscene path");
        int width = Integer.getInteger("width",960);
        int frames = Integer.getInteger("frames",96);
        int mode = Integer.getInteger("mode",2);
        if (width < 128 || width > 4096 || width%16 != 0 || frames < 8 || frames > 4096 || mode < -1 || mode > 3)
            throw new IllegalArgumentException("Use a multiple of 16 from 128 to 4096, 8..4096 frames and mode -1..3");
        var scene = SceneSnapshot.load(Path.of(args[0]));
        NativeBridge.load();
        try {
            scene.uploadRealtime();
            new LiveStability(scene,width,mode).measure(frames);
        } finally {
            NativeBridge.close();
        }
    }
}
