import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Study the moments either side of a clearing. Each offset is measured
 * in blocks along the captured horizontal wind. Nothing advances on
 * the ground. The lens, moon, waves and animation clock stay locked.
 */
public final class CloudStudy {
    public static void main(String[] args) throws Exception {
        if (args.length < 3)
            throw new IllegalArgumentException("source.sgscene newFolder signedBlocks ...");
        var source = Path.of(args[0]);
        var shot = SceneSnapshot.load(source);
        var sky = Environment.from(shot.camera);
        double x = sky.cloudDisplacementX(), z = sky.cloudDisplacementZ();
        var step = Environment.from(shot.camera).cloudTravel(1);
        double dx = step.cloudDisplacementX(), dz = step.cloudDisplacementZ();
        var output = Files.createDirectory(Path.of(args[1]));
        for (int i = 2; i < args.length; i++) {
            int distance = Integer.parseInt(args[i]);
            var file = output.resolve("wind" + distance + ".sgscene");
            if (Files.exists(file)) throw new IllegalArgumentException("Duplicate offset " + distance);
            shot.camera = sky.cloudDisplacement(x + distance * dx, z + distance * dz).snapshot();
            shot.save(file);
            var saved = Environment.from(shot.camera);
            System.out.printf(Locale.ROOT, "%s  displacement %.3f %.3f%n",
                    file, saved.cloudDisplacementX(), saved.cloudDisplacementZ());
        }
    }
}
