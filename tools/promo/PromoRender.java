import java.lang.reflect.*;
import java.nio.file.*;
import java.util.Properties;

/**
 * One promo still through the real render queue path (RenderQueue.renderPhoto: Adaptive, OIDN, EXRs, final.png,
 * render.txt) with the user's job settings, at a given size and time:
 * java -cp <jar>;. PromoRender.java <settings .job> <scene.sgscene> <output id> <seconds> [w] [h]
 * Outputs go to ./spectralgi/renders/<id>/. -Ddenoiser=NONE keeps final.png raw, -Dsamples=N stops after N iterations
 * (for figures: convergence series, equal-time comparisons without a denoiser).
 */
public final class PromoRender {
    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(Path.of(a[0]))) { p.load(in); }
        int w = a.length > 4 ? Integer.parseInt(a[4]) : 1280, h = a.length > 5 ? Integer.parseInt(a[5]) : 720;
        p.setProperty("width", "" + w); p.setProperty("height", "" + h);
        p.setProperty("timeLimit", a[3]); p.setProperty("samples", System.getProperty("samples", "0")); p.setProperty("noiseThreshold", "0");
        p.setProperty("denoiser", System.getProperty("denoiser", "OIDN")); p.setProperty("png", "true"); p.setProperty("exr", "true"); p.setProperty("devices", "GPU");
        Class<?> os = Class.forName("dev.spectralgi.OfflineSettings");
        Method load = os.getDeclaredMethod("load", Properties.class); load.setAccessible(true);
        Object settings = load.invoke(null, p);
        Class<?> jobC = Class.forName("dev.spectralgi.RenderQueue$Job");
        Object job = jobC.getDeclaredConstructor().newInstance();
        jobC.getField("id").set(job, a[2]);
        jobC.getField("scene").set(job, Path.of(a[1]));
        jobC.getField("settings").set(job, settings);
        Class<?> nb = Class.forName("dev.spectralgi.NativeBridge");
        nb.getMethod("load").invoke(null);
        long t0 = System.nanoTime();
        Class.forName("dev.spectralgi.RenderQueue").getMethod("renderPhoto", jobC).invoke(null, job);
        System.out.printf("PROMO RENDER %s done in %.0f s (noise %.4f relMSE %.4g MAPE %.4f)%n", a[2], (System.nanoTime() - t0) * 1e-9,
                jobC.getField("noise").getDouble(job), jobC.getField("relMse").getDouble(job), jobC.getField("mape").getDouble(job));
        nb.getMethod("offlineClose").invoke(null); nb.getMethod("close").invoke(null);
    }
}
