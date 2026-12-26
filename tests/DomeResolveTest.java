import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A deterministic, structured night sky should survive reconstruction at every scale.
 *  The independent sky lookup must never replace a surface or a spectral detector. */
public final class DomeResolveTest {
    static final int W = 960, H = 540;
    static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    static float[] camera() {
        float[] c = new float[32];
        c[1] = 63; c[4] = c[6] = 1; c[11] = -1;
        c[12] = .69f; c[13] = (float) W / H;
        c[15] = -1; c[23] = 160; c[24] = .6f; c[27] = 36; c[29] = 1;
        return Environment.from(c).sky(true, 2.2f).night(1, 0).snapshot();
    }
    static int[] frame(float[] c, int[] size, int frames) {
        return frame(c, size, frames, 0);
    }
    static int[] frame(float[] c, int[] size, int frames, int flags) {
        for (int i = 0; i < frames; i++) {
            NativeBridge.render(0, size == null ? W : size[0], size == null ? H : size[1], c,
                    (size == null ? 1 : 9) | flags, 4, 0);
        }
        if (size != null && !NativeBridge.dlssActive()) throw new AssertionError(NativeBridge.dlssStatus());
        var out = bytes(4 * W * H);
        NativeBridge.readback(out);
        int[] result = new int[W * H];
        out.asIntBuffer().get(result);
        return result;
    }
    static int green(int c) { return (c >>> 8) & 255; }
    // The negative linear green of a detector sensitive only to X is
    // observable from post and from neighbouring immutable pixel reads.
    // -G/R = (0.969266 / whiteG) / (3.2404542 / whiteR).
    static void signedSensor(float[] base, int[] size) {
        float[] c = GraphicsProgram.compile("""
                spectralgi 1
                key = 0
                sky = .22
                sensor = vec3(.25,0,0)
                post = vec3(-value.y,-tap(uv).y,.38*value.x)
                """).apply(base);
        c[27] = 1;
        int[] out = frame(c, size, 48);
        ByteBuffer data = bytes(W * H * 12);
        NativeBridge.readReconstructed(data, W, H);
        double red = 0, green = 0;
        for (int i = 0; i < W * H; i++) {
            red += data.getFloat(12 * i);
            green += data.getFloat(12 * i + 4);
        }
        if (!(red > 0 && green < 0 && Math.abs(-green / red - .38) < .025))
            throw new AssertionError("reconstruction lost signed RGB " + red + " " + green);
        long light = 0, taps = 0, ratio = 0;
        for (int color : out) {
            int r = color & 255, g = green(color), b = (color >>> 16) & 255;
            light += r;
            taps += Math.abs(g-r);
            ratio += Math.abs(b-r);
        }
        int n = out.length;
        System.out.printf(Locale.ROOT, "X detector response %.3f tap difference %.4f ratio error %.4f%n",
                (double) light/n, (double) taps/n, (double) ratio/n);
        if (light < 25L*n || light > 220L*n || taps > n || ratio > 4L*n)
            throw new AssertionError("lost signed detector response");
    }
    static void stellar(float[] base, int[] size) {
        String bands = """
                spectralgi 1
                key = 0
                airglow = vec3(.06,.10,.06) * pow(abs(dir.y),2) * (.1+noise(15*dir))
                sky_bands = vec3(exp(-pow((lambda-630)/3,2)),exp(-pow((lambda-557.7)/3,2)),.01)
                """;
        float[] sky=Environment.from(base).stellarSky(true).snapshot();
        float[] c=GraphicsProgram.compile(bands).apply(sky);
        int budget=NativeBridge.SPECTRAL_BALANCED | NativeBridge.SPECTRAL_WALK;
        int[] exact=frame(c,null,2,budget);
        int[] shown=frame(c,size,24,budget);
        long error=0,energy=0;
        int bright=0;
        for(int i=0;i<shown.length;i++) {
            error+=Math.abs(green(exact[i])-green(shown[i]));
            energy+=green(shown[i]);
            if(green(shown[i])>220) ++bright;
        }
        int n=shown.length;
        System.out.printf(Locale.ROOT,"stellar + bands MAE %.6f mean %.3f bright %d%n",error/(double)n,energy/(double)n,bright);
        if(error>.12*n || energy<20L*n || bright<50) throw new AssertionError("stellar sky reconstruction");
        float[] blind=GraphicsProgram.compile(bands+"sensor=0").apply(sky);
        int max=0;
        for(int pixel:frame(blind,size,24,budget)) max=Math.max(max,green(pixel));
        if(max>2) throw new AssertionError("sky ignored detector");
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1, 1, bytes(4).putInt(0, 0xff000000));
            NativeBridge.look(0, 0);
            float[] c = camera();
            int[] exact = frame(c, null, 1);
            for (int mode : new int[]{1, 3}) {
                int[] size = NativeBridge.dlss(W, H, mode);
                if (size == null) throw new AssertionError(NativeBridge.dlssStatus());
                int[] shown = frame(c, size, 24);
                long error = 0;
                int max = 0, n = 0, sky = 0;
                for (int i = 0; i < shown.length; i++) {
                    int x = i % W - W / 2, y = i / W - H / 2;
                    if (x*x + y*y < 64) continue; // the disc has a separate pixel integral
                    if ((shown[i] >>> 24) != 255) throw new AssertionError("coverage");
                    int e = Math.abs(green(exact[i]) - green(shown[i]));
                    error += e; max = Math.max(max, e); sky += green(shown[i]); n++;
                }
                System.out.printf(Locale.ROOT, "%dx%d sky MAE %.6f max %d mean %.3f%n",
                        size[0], size[1], (double) error/n, max, (double) sky/n);
                int center = H/2 * W + W/2;
                if (sky < 15*n || (double) error/n > .08 || max > 2 || green(shown[center]) < 235)
                    throw new AssertionError("sky mismatch or lost moon");
            }
            int[] size = NativeBridge.dlss(W, H, 2);
            if (size == null) throw new AssertionError(NativeBridge.dlssStatus());
            float[] blind = GraphicsProgram.compile("spectralgi 1\nsensor=0").apply(c);
            int[] dark = frame(blind, size, 24);
            if (green(dark[H/2*W+W/2]) > 2) throw new AssertionError("bypassed detector");
            signedSensor(c, size);
            stellar(c, size);
            var q = bytes(100);
            for (int i = 0; i < 4; i++) q.putFloat(i < 2 ? -1 : 1).putFloat(1)
                    .putFloat(i == 0 || i == 3 ? -1 : 1).putFloat(.5f).putFloat(.5f).putInt(-1);
            NativeBridge.section(0, 4, 0, q.putInt(0).flip(), 1);
            int[] blocked = frame(c, size, 40);
            int center = H/2*W + W/2;
            if (green(blocked[center]) > 80 || green(blocked[center + 400]) < 10)
                throw new AssertionError("lost foreground or background");
            System.out.println("PASS full-resolution sky, lunar halo, spectral detector, occlusion");
        } finally { NativeBridge.close(); }
    }
}
