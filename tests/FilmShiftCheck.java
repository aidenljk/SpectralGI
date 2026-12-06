import dev.spectralgi.NativeBridge;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Film shift of the offline renderer (OfflineParams.filmShift, the per-frame jitter of Ray Reconstruction cinema frames):
 * with the film shifted by exactly one pixel, pixel x must show what pixel x + 1 shows unshifted. Per integrator (PT:
 * camera rays; BDPT: camera rays and light-tracing splats) on a captured scene, mean |difference| per pixel of
 *   aligned:    shifted[x]  vs unshifted[x + 1]
 *   misaligned: shifted[x]  vs unshifted[x]
 *   noise:      unshifted (seed 2)[x] vs unshifted[x]
 * PASS when aligned is within 15% of the noise floor and misaligned is clearly above it, for both shift directions.
 * java --enable-native-access=ALL-UNNAMED -cp <jar> FilmShiftCheck.java <scene.sgscene> ['-Dpasses=64']
 */
public final class FilmShiftCheck {
    static final int W = 320, H = 180;

    static float[] settings(int integrator, int seed) {   // OfflineSettings.toNative layout, box filter, PT/BDPT
        return new float[]{0, 3, 1, 1, 0, 8, 1, 0, 1, 0, 0, 64, 8, .75f, .012f, .5f, 0, seed, integrator, .05f, .75f, .3f, 0, 0, 0, 0};
    }

    static float[] render(float[] cam, int integrator, int seed, float sx, float sy, int passes) {
        NativeBridge.offlineFilm(sx, sy, false);
        NativeBridge.offlineBegin(W, H, settings(integrator, seed), cam, null, true);
        for (int p = 0; p < passes; ++p) NativeBridge.offlineRender(integrator == 0 ? 16 : 1, 0, 0, W, H);
        ByteBuffer s = ByteBuffer.allocateDirect(16 * W * H).order(ByteOrder.nativeOrder());
        NativeBridge.offlineRead(s, null, null, null, null);
        float[] img = new float[3 * W * H];
        for (int i = 0; i < W * H; ++i) {
            float n = Math.max(1e-9f, s.getFloat(16 * i + 12));
            for (int c = 0; c < 3; ++c) img[3 * i + c] = s.getFloat(16 * i + 4 * c) / n;
        }
        return img;
    }

    /** median |a[x, y] - b[x + dx, y + dy]| over the interior (luminance; the median: fireflies of either image do not
     *  decide it) */
    static double diff(float[] a, float[] b, int dx, int dy) {
        double[] d = new double[(W - 8) * (H - 8)]; int n = 0;
        for (int y = 4; y < H - 4; ++y) for (int x = 4; x < W - 4; ++x) {
            int i = 3 * (y * W + x), j = 3 * ((y + dy) * W + x + dx);
            d[n++] = Math.abs(.2126 * (a[i] - b[j]) + .7152 * (a[i + 1] - b[j + 1]) + .0722 * (a[i + 2] - b[j + 2]));
        }
        java.util.Arrays.sort(d);
        return d[n / 2];
    }

    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int passes = Integer.getInteger("passes", 256);
        NativeBridge.load();
        boolean pass = true;
        try {
            Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
            Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
            Object snap = load.invoke(null, Path.of(a[0]));
            Method upload = sc.getDeclaredMethod("upload"); upload.setAccessible(true);
            upload.invoke(snap);
            float[] cam = ((float[]) sc.getField("camera").get(snap)).clone();
            cam[13] = (float) W / H;
            for (int integrator : new int[]{0, 2}) {
                String name = integrator == 0 ? "PT  " : "BDPT";
                float[] base = render(cam, integrator, 1, 0, 0, passes);
                float[] other = render(cam, integrator, 2, 0, 0, passes);
                float[] third = render(cam, integrator, 3, 0, 0, passes);
                double noise = Math.max(diff(other, base, 0, 0), diff(third, base, 0, 0));
                System.out.printf("%s noise floor (seeds 2, 3 vs 1): %.5f %.5f%n", name, diff(other, base, 0, 0), diff(third, base, 0, 0));
                int seed = 4;
                for (int[] d : new int[][]{{1, 0}, {0, 1}, {-1, 0}, {0, -1}}) {
                    float[] shifted = render(cam, integrator, seed++, d[0], d[1], passes);
                    double aligned = diff(shifted, base, d[0], d[1]), mis = diff(shifted, base, 0, 0);
                    boolean ok = aligned <= 1.15 * noise && mis >= 1.5 * noise;
                    pass &= ok;
                    System.out.printf("%s shift (%+d, %+d): aligned %.5f  misaligned %.5f  noise %.5f  %s%n",
                                      name, d[0], d[1], aligned, mis, noise, ok ? "ok" : "FAIL");
                }
            }
            System.out.println(pass ? "PASS: film shift moves every technique's image by the shift" : "FAIL");
        } finally {
            NativeBridge.offlineFilm(0, 0, false);
            NativeBridge.offlineClose(); NativeBridge.close();
        }
    }
}
