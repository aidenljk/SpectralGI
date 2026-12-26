import dev.spectralgi.FilmFrame;
import dev.spectralgi.FilmSpace;
import dev.spectralgi.NativeBridge;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Post-process of a cinema render with frame-NNNNN.aov dumps (FilmFrame): OptiX temporal denoiser with 2x
 * upscaling (TEMPORAL_UPSCALE2X: beauty + albedo + camera-space normal + flow) in frame order, then the real-time
 * display curve (filmic shoulder, sRGB) at one exposure for the whole clip (median of the recorded exposures x scale).
 * java -cp <jar>;. CinemaUpscale.java <render dir> <out dir> [exposure scale] [first] [count] [mode]
 * mode: oidnup (default: OIDN per frame, then the temporal 2x upscaler), up (the temporal 2x upscaler on the raw frame), plain (1x raw, tone-mapped only),
 * oidn (1x OIDN per frame, for comparison).
 * -Dclamp=k (default 4, 0 = off): isolated peaks - pixels whose luminance exceeds k x the brightest of their 8
 * neighbours - are scaled down to that before denoising (the upscaler keeps single bright pixels as detail and they
 * twinkle from frame to frame; multi-pixel highlights, edges and the glass's dispersion streaks are not touched).
 */
public final class CinemaUpscale {
    static final float CLAMP = Float.parseFloat(System.getProperty("clamp", "4"));

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]), out = Path.of(a[1]);
        float scale = a.length > 2 ? Float.parseFloat(a[2]) : 1f;
        int first = a.length > 3 ? Integer.parseInt(a[3]) : 0;
        String mode = a.length > 5 ? a[5] : "oidnup";
        List<Path> files = new ArrayList<>();
        for (int f = first; ; ++f) {
            Path p = dir.resolve(String.format("frame-%05d.aov", f));
            if (!Files.exists(p)) break;
            files.add(p);
        }
        if (a.length > 4) files = files.subList(0, Math.min(files.size(), Integer.parseInt(a[4])));
        if (files.isEmpty()) throw new IllegalStateException("no frame-NNNNN.aov in " + dir);
        float[] ex = new float[files.size()];
        for (int i = 0; i < ex.length; ++i) ex[i] = FilmFrame.exposureOf(files.get(i));
        float[] sorted = ex.clone(); Arrays.sort(sorted);
        float exposure = sorted[sorted.length / 2] * scale;
        System.out.printf("CinemaUpscale: %d frames, exposure %.4f (median %.4f, range %.4f..%.4f), mode %s%n", files.size(), exposure,
                sorted[sorted.length / 2], sorted[0], sorted[sorted.length - 1], mode);
        Files.createDirectories(out);
        NativeBridge.loadOffline();
        try (var writers = Executors.newFixedThreadPool(3)) {
            Deque<Future<?>> pending = new ArrayDeque<>();
            FilmSpace previous = null;
            long t0 = System.nanoTime();
            for (int i = 0; i < files.size(); ++i) {
                FilmFrame f = FilmFrame.read(files.get(i));
                int w = f.w(), h = f.h();
                int clamped = f.despeckle(CLAMP);
                if (i % 24 == 0) System.out.printf("  frame %d: %d isolated peaks clamped (k = %.1f)%n", i, clamped, CLAMP);
                float[] shown = switch (mode) {
                    case "plain", "up" -> f.beauty();
                    case "oidn", "oidnup" -> f.denoise(files.get(i));
                    default -> throw new IllegalArgumentException("Unknown mode " + mode);
                };
                if (mode.endsWith("up")) {
                    FilmSpace space = FilmSpace.spectral(f.camera());
                    shown = f.upscale(shown, space != previous);
                    previous = space;
                    w *= 2;
                    h *= 2;
                }
                // Only the display plane crosses the thread boundary. Limit outstanding
                // images even for very long clips or a slow output volume.
                final int ww = w, hh = h;
                final Path target = out.resolve(String.format("frame-%05d.png", first + i));
                shown = f.compositeWeather(files.get(i), shown, w, h);
                float[] display = f.develop(files.get(i), shown, w, h, exposure, Boolean.getBoolean("look"));
                pending.add(writers.submit(() -> { FilmFrame.writePng(target, ww, hh, display); return null; }));
                if (pending.size() >= 3) pending.removeFirst().get();
                if (i % 24 == 0) System.out.printf("  frame %d/%d  %.1f s%n", i, files.size(), (System.nanoTime() - t0) * 1e-9);
            }
            for (Future<?> p : pending) p.get();
            System.out.printf("CinemaUpscale done: %d frames in %.1f s -> %s%n", files.size(), (System.nanoTime() - t0) * 1e-9, out);
        } finally {
            NativeBridge.offlineClose();
        }
    }
}
