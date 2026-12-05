import java.lang.reflect.*;
import java.nio.file.*;
import java.util.Properties;
import java.util.function.BooleanSupplier;

/**
 * A promo clip through the real cinema path (Cinema.render: replayed recording, keyframe track, Adaptive warm start)
 * with the given job settings, per-frame time and size; run with -Dspectralgi.cinemaAov=true so every frame also
 * leaves frame-NNNNN.aov for the post-process upscaling denoiser (CinemaUpscale.java):
 * java -Dspectralgi.cinemaAov=true -cp <jar>;. PromoVideo.java <settings .job> <recording dir> <id> <seconds per frame>
 *      <w> <h> <fps> [max frames]
 * Outputs go to ./spectralgi/renders/<id>/ (frame-NNNNN.exr raw, .png raw preview, .aov, render.txt).
 */
public final class PromoVideo {
    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(Path.of(a[0]))) { p.load(in); }
        p.setProperty("width", a[4]); p.setProperty("height", a[5]); p.setProperty("fps", a[6]);
        p.setProperty("timeLimit", a[3]); p.setProperty("samples", "0"); p.setProperty("noiseThreshold", "0");
        p.setProperty("denoiser", "NONE"); p.setProperty("png", "true"); p.setProperty("exr", "true"); p.setProperty("devices", "GPU");
        p.setProperty("type", "cinema");
        int max = a.length > 7 ? Integer.parseInt(a[7]) : Integer.MAX_VALUE;
        Class<?> os = Class.forName("dev.spectralgi.OfflineSettings");
        Method load = os.getDeclaredMethod("load", Properties.class); load.setAccessible(true);
        Object settings = load.invoke(null, p);
        Class<?> jobC = Class.forName("dev.spectralgi.RenderQueue$Job");
        Object job = jobC.getDeclaredConstructor().newInstance();
        jobC.getField("id").set(job, a[2]);
        jobC.getField("type").set(job, "cinema");
        jobC.getField("scene").set(job, Path.of(a[1]));
        jobC.getField("settings").set(job, settings);
        Class<?> nb = Class.forName("dev.spectralgi.NativeBridge");
        nb.getMethod("load").invoke(null);
        Path out = Path.of("spectralgi", "renders", a[2]);
        long t0 = System.nanoTime();
        BooleanSupplier stop = () -> {
            try (var s = Files.list(out)) {
                long done = s.filter(f -> f.getFileName().toString().endsWith(".exr")).count();
                if (done > 0) System.out.printf("PROMO VIDEO %s: %d frames, %.0f s%n", a[2], done, (System.nanoTime() - t0) * 1e-9);
                return done >= max;
            } catch (Exception e) { return false; }
        };
        Class<?> cinema = Class.forName("dev.spectralgi.Cinema");
        Method render = cinema.getDeclaredMethod("render", jobC, BooleanSupplier.class); render.setAccessible(true);
        render.invoke(null, job, stop);
        System.out.printf("PROMO VIDEO %s done in %.0f s%n", a[2], (System.nanoTime() - t0) * 1e-9);
        nb.getMethod("offlineClose").invoke(null); nb.getMethod("close").invoke(null);
    }
}
