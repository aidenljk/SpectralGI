import dev.spectralgi.*;
import java.nio.file.*;
import java.util.Properties;

/**
 * Pause / resume of a photo job: pause twice at known image counts, check that
 * a checkpoint was written, render again and check that it resumed (samples keep counting) and that the checkpoint is
 * removed when the job completes its sample budget. Run from a scratch directory:
 *   java '-Dscene=<.sgscene>' ['-Dmode=ADAPTIVE'|'-Dmode=PATH'] ['-Dprops=waterDispersion=true;seed=2']
 *     ['-Dsamples=4000'] -cp <jar> CheckpointTest.java        (properties before the source file)
 */
public final class CheckpointTest {
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            Properties p = new Properties();
            String mode = System.getProperty("mode", "ADAPTIVE");
            p.setProperty("mode", mode.equals("ADAPTIVE") ? "ADAPTIVE" : "MANUAL"); p.setProperty("integrator", mode.equals("ADAPTIVE") ? "PATH" : mode);
            p.setProperty("width", "320"); p.setProperty("height", "180"); p.setProperty("samples", System.getProperty("samples", "4000")); p.setProperty("denoiser", "NONE");
            p.setProperty("devices", "GPU"); p.setProperty("png", "false");
            // extra settings, e.g. '-Dprops=waterDispersion=true;seed=2'
            for (String kv : System.getProperty("props", "").split(";")) { int e = kv.indexOf('='); if (e > 0) p.setProperty(kv.substring(0, e).trim(), kv.substring(e + 1).trim()); }
            RenderQueue.Job job = new RenderQueue.Job();
            job.id = "checkpoint-test-" + mode.toLowerCase(); job.scene = Path.of(System.getProperty("scene"));
            job.settings = OfflineSettings.load(p);
            int budget = Integer.parseInt(p.getProperty("samples"));
            if (budget < 3) throw new IllegalArgumentException("Need at least three image passes");
            Path cp = Path.of("spectralgi/renders/" + job.id + "/checkpoint.bin");
            if (Files.exists(cp)) throw new IllegalStateException("Use a fresh test directory: " + cp);
            for (int round = 0; round < 3; ++round) {
                int previous = job.samples;
                int end = round < 2 ? (int)((round + 1L) * budget / 3) : Integer.MAX_VALUE;
                RenderQueue.renderPhoto(job, () -> job.samples >= end);
                System.out.printf("round %d: samples %d, checkpoint %s%n", round, job.samples, Files.exists(cp) ? "present" : "absent");
                if (job.samples <= previous || Files.exists(cp) != (round < 2))
                    throw new AssertionError("Expected progress and two pauses before completion; use a longer sample budget if necessary");
            }
            if (job.samples != Integer.parseInt(p.getProperty("samples")))
                throw new AssertionError("Wrong final image count: " + job.samples);
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
