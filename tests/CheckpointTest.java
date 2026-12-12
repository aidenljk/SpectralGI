import dev.spectralgi.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.Properties;
import java.util.concurrent.FutureTask;

/**
 * Pause / resume of a photo job: render a snapshot for a few seconds, stop (as the queue's stop button does), check that
 * a checkpoint was written, render again and check that it resumed (samples keep counting) and that the checkpoint is
 * removed when the job completes its sample budget. Run from a scratch directory:
 *   java '-Dscene=<.sgscene>' ['-Dmode=ADAPTIVE'|'-Dmode=PATH'] ['-Dprops=waterDispersion=true;seed=2']
 *     ['-Dsamples=4000'] -cp <jar> CheckpointTest.java        (properties before the source file)
 */
public final class CheckpointTest {
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            Field stop = RenderQueue.class.getDeclaredField("stopRequested"); stop.setAccessible(true);
            Properties p = new Properties();
            String mode = System.getProperty("mode", "ADAPTIVE");
            p.setProperty("mode", mode.equals("ADAPTIVE") ? "ADAPTIVE" : "MANUAL"); p.setProperty("integrator", mode.equals("ADAPTIVE") ? "PATH" : mode);
            p.setProperty("width", "320"); p.setProperty("height", "180"); p.setProperty("samples", System.getProperty("samples", "4000")); p.setProperty("denoiser", "NONE");
            p.setProperty("devices", "GPU"); p.setProperty("png", "false");
            // extra settings, e.g. '-Dprops=waterDispersion=true;seed=2'
            for (String kv : System.getProperty("props", "").split(";")) { int e = kv.indexOf('='); if (e > 0) p.setProperty(kv.substring(0, e).trim(), kv.substring(e + 1).trim()); }
            RenderQueue.Job job = new RenderQueue.Job();
            job.id = "checkpoint-test-" + mode.toLowerCase(); job.scene = Path.of(System.getProperty("scene"));
            Method load = OfflineSettings.class.getDeclaredMethod("load", Properties.class);
            job.settings = (OfflineSettings) load.invoke(null, p);
            Path cp = Path.of("spectralgi/renders/" + job.id + "/checkpoint.bin");
            if (Files.exists(cp)) throw new IllegalStateException("Use a fresh test directory: " + cp);
            for (int round = 0; round < 3; ++round) {
                stop.setBoolean(null, false);
                int previous = job.samples;
                FutureTask<Void> render = new FutureTask<>(() -> { RenderQueue.renderPhoto(job); return null; });
                new Thread(render).start();
                if (round < 2) { Thread.sleep(4000); stop.setBoolean(null, true); }
                render.get();
                System.out.printf("round %d: samples %d, checkpoint %s%n", round, job.samples, Files.exists(cp) ? "present" : "absent");
                if (job.samples <= previous || Files.exists(cp) != (round < 2))
                    throw new AssertionError("Expected progress and two pauses before completion; use a longer sample budget if necessary");
            }
            if (job.samples != Integer.parseInt(p.getProperty("samples")))
                throw new AssertionError("Wrong final image count: " + job.samples);
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
