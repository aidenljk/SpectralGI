import dev.spectralgi.*;
import java.io.Reader;
import java.nio.file.*;
import java.util.Properties;

/** Raw independent-seed comparisons in a single JVM so the first OptiX compile is outside all render budgets.
 * Run in an empty scratch directory with the mod jar on the class path. See docs/validation.md.
 */
public final class ReefBench {
    public static void main(String[] args) throws Exception {
        Properties base = new Properties();
        try (Reader r = Files.newBufferedReader(Path.of(args[0]))) { base.load(r); }
        Path scene = Path.of(args[1]).toAbsolutePath();
        NativeBridge.load();
        try {
            for (String seed : System.getProperty("seeds", "7,1009,42,4093").split(",")) {
                Properties p = (Properties)base.clone();
                p.setProperty("mode", "ADAPTIVE");
                p.setProperty("adaptiveMerging", "true");
                p.setProperty("manifold", "false");
                p.setProperty("denoiser", "NONE");
                p.setProperty("devices", "GPU");
                p.setProperty("seed", seed);
                p.setProperty("timeLimit", System.getProperty("seconds", "22"));
                p.setProperty("samples", "0");
                p.setProperty("noiseThreshold", "0");
                p.setProperty("width", System.getProperty("w", "480"));
                p.setProperty("height", System.getProperty("h", "270"));
                p.setProperty("waterDispersion", System.getProperty("disp", "false"));
                RenderQueue.Job job = new RenderQueue.Job();
                job.id = "reef-" + Integer.parseInt(seed);
                job.scene = scene;
                job.settings = OfflineSettings.load(p);
                RenderQueue.renderPhoto(job);
                Path dir = Path.of("spectralgi/renders", job.id);
                Files.copy(dir.resolve("beauty.exr"), Path.of(seed + ".exr"));
                System.out.printf("seed %s %d passes, %.3f seconds%n", seed, job.samples, job.seconds);
                System.out.println(NativeBridge.offlineAdaptive());
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}