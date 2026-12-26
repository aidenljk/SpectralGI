import dev.spectralgi.NativeBridge;
import dev.spectralgi.OfflineSettings;
import dev.spectralgi.RenderQueue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Render a recording with a per-frame time budget. Set spectralgi.cinemaOutput=aov
 * for an intermediate reconstruction pass. Arguments are the job, recording,
 * output ID, seconds per frame, width, height, fps and optional exclusive end.
 */
public final class PromoVideo {
    public static void main(String[] a) throws Exception {
        if (a.length < 7 || a.length > 8 || Integer.parseInt(a[3]) < 1)
            throw new IllegalArgumentException("Expected job, recording, ID, seconds, width, height, fps and optional end");
        var p = new Properties();
        try (var in = Files.newBufferedReader(Path.of(a[0]))) { p.load(in); }
        p.setProperty("width", a[4]);
        p.setProperty("height", a[5]);
        p.setProperty("fps", a[6]);
        p.setProperty("timeLimit", a[3]);
        p.setProperty("samples", "0");
        p.setProperty("noiseThreshold", "0");
        p.setProperty("denoiser", "NONE");
        p.setProperty("png", "true");
        p.setProperty("exr", "true");
        p.setProperty("devices", "GPU");
        if (a.length == 8 && Integer.parseInt(a[7]) > 0) System.setProperty("spectralgi.cinemaEnd", a[7]);
        var job = new RenderQueue.Job();
        job.id = a[2];
        job.type = "cinema";
        job.scene = Path.of(a[1]);
        job.settings = OfflineSettings.load(p);
        long t0 = System.nanoTime();
        int[] last = {-1};
        NativeBridge.loadOffline();
        try {
            RenderQueue.renderCinema(job, () -> {
                int percent = (int)(100 * job.progress);
                if (percent > last[0]) {
                    last[0] = percent;
                    System.out.printf("PROMO VIDEO %s: %d%%, %.0f s%n", job.id, percent, (System.nanoTime() - t0) * 1e-9);
                }
                return false;
            });
            System.out.printf("PROMO VIDEO %s done in %.0f s%n", job.id, (System.nanoTime() - t0) * 1e-9);
        } finally {
            NativeBridge.offlineClose();
        }
    }
}
