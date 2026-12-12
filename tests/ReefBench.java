import dev.spectralgi.*;
import java.io.Reader;
import java.nio.file.*;
import java.util.HashSet;
import java.util.Properties;

/** Raw independent-seed comparisons in a single JVM so the first OptiX compile is outside all render budgets.
 * Run in an empty scratch directory with the mod jar on the class path. See docs/validation.md.
 */
public final class ReefBench {
    public static void main(String[] args) throws Exception {
        Properties base = new Properties();
        try (Reader r = Files.newBufferedReader(Path.of(args[0]))) { base.load(r); }
        Path scene = Path.of(args[1]).toAbsolutePath();
        String[] seeds = System.getProperty("seeds", "7,1009,42,4093").split(",");
        var unique = new HashSet<Float>();  // The native settings buffer carries seeds as floats.
        for (String seed : seeds) {
            int n = Integer.parseInt(seed);
            if (n < 0 || !unique.add((float)n)) throw new IllegalArgumentException("Invalid or repeated seed: " + seed);
            if (Files.exists(Path.of("spectralgi/renders/reef-" + n)) || Files.exists(Path.of(seed + ".exr")))
                throw new IllegalStateException("Use a fresh benchmark directory for seed " + n);
        }
        int seconds = Integer.getInteger("seconds", 22);
        if (seconds < 1) throw new IllegalArgumentException("Need a positive render budget");
        NativeBridge.load();
        try {
            for (String seed : seeds) {
                Properties p = (Properties)base.clone();
                p.setProperty("mode", "ADAPTIVE");
                p.setProperty("adaptiveMerging", "true");
                p.setProperty("strict", "true");
                p.setProperty("volumes", "true");
                p.setProperty("dispersion", "true");
                p.setProperty("manifold", "false");
                p.setProperty("denoiser", "NONE");
                p.setProperty("devices", "GPU");
                p.setProperty("seed", seed);
                p.setProperty("timeLimit", Integer.toString(seconds));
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
                if (job.samples < 2 || !(job.seconds >= seconds))
                    throw new AssertionError("Incomplete timed render for seed " + seed);
                Path dir = Path.of("spectralgi/renders", job.id);
                Files.copy(dir.resolve("beauty.exr"), Path.of(seed + ".exr"));
                System.out.printf("seed %s %d passes, %.3f seconds%n", seed, job.samples, job.seconds);
                System.out.println(NativeBridge.offlineAdaptive());
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}