import java.lang.reflect.*;
import java.nio.file.*;

/**
 * Re-denoises a finished render with the current OIDN setup: <render dir> (beauty/albedo/normal.exr) <scene.sgscene>
 * <out.png> <w> <h>. Writes the PNG with the snapshot's exposure (as final.png).
 */
public final class DenoiseTest {
    static float[] load(Path exr, int w, int h) throws Exception {
        double[][] c = ExrOutliers.rgb(exr, w, h);                 // file rows, top first
        float[] out = new float[3 * w * h];
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x)
            for (int k = 0; k < 3; ++k) out[3 * ((h - 1 - y) * w + x) + k] = (float)c[y * w + x][k];   // renderer order: bottom row first
        return out;
    }
    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]); int w = Integer.parseInt(a[3]), h = Integer.parseInt(a[4]);
        Class<?> nb = Class.forName("dev.spectralgi.NativeBridge"); nb.getMethod("load").invoke(null);
        float[] beauty = load(dir.resolve("beauty.exr"), w, h), albedo = load(dir.resolve("albedo.exr"), w, h), normal = load(dir.resolve("normal.exr"), w, h);
        Class<?> q = Class.forName("dev.spectralgi.RenderQueue");
        Method den = q.getDeclaredMethod("denoise", int.class, int.class, float[].class, float[].class, float[].class); den.setAccessible(true);
        long t0 = System.nanoTime();
        float[] out = (float[])den.invoke(null, w, h, beauty, albedo, normal);
        System.out.printf("denoised in %.0f ms%n", (System.nanoTime() - t0) * 1e-6);
        Class<?> ss = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = ss.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object scene = load.invoke(null, Path.of(a[1]));
        Field ex = ss.getDeclaredField("exposure"); ex.setAccessible(true);
        float exposure = ((Number)ex.get(scene)).floatValue();
        Method png = q.getDeclaredMethod("writePng", Path.class, int.class, int.class, float[].class, float.class); png.setAccessible(true);
        png.invoke(null, Path.of(a[2]), w, h, out, exposure);
        System.out.println("wrote " + a[2] + " exposure " + exposure);
        Method close = nb.getMethod("close"); close.invoke(null);
    }
}
