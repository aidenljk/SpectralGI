package dev.spectralgi.material;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static dev.spectralgi.material.LabPreview.*;

/** Render a comparison or replay a saved one with the same inputs as the UI. */
public final class LabBatch {
    private LabBatch() {}

    public static void main(String[] args) {
        try {
            run(args);
        } catch (IOException | IllegalArgumentException problem) {
            System.err.println("Material comparison failed: " + problem.getMessage());
            System.exit(1);
        }
    }

    static LabTake.Recipe parse(String[] request) throws IOException {
        if (request.length == 1) return LabTake.Recipe.read(Path.of(request[0]));
        if (request.length < 12) throw new IllegalArgumentException("Use tools/materials/lab/run.py --render");
        int id = Integer.parseInt(request[0]);
        Setup s = Setup.defaults(id);
        Quality q = Quality.valueOf(request[1].toUpperCase(Locale.ROOT));
        int rough = request[2].equals("-") ? s.rough() : Integer.parseInt(request[2]);
        Setup test = new Setup(id, s.tint(), rough, Integer.parseInt(request[3]), Integer.parseInt(request[4]),
                Integer.parseInt(request[5]), Integer.parseInt(request[6]), Integer.parseInt(request[7]),
                request[8].equals("plane"), Integer.parseInt(request[9]));
        double u = Double.parseDouble(request[10]), v = Double.parseDouble(request[11]);
        if (!(u >= 0 && u < 1 && v >= 0 && v < 1)) throw new IllegalArgumentException("Expected U,V in [0,1)");
        List<Path> files = Arrays.stream(request).skip(12).map(Path::of).toList();
        Program p = files.isEmpty() ? Program.compile(LabTake.EMPTY) : LabTake.load(files);
        return new LabTake.Recipe(test, p, q, 0, u, v);
    }

    static LabTake renderRequest(LabTake.Recipe recipe) {
        var take = LabTake.expose(recipe.setup(), recipe.program(), recipe.quality(), null, recipe.u(), recipe.v());
        int n = take.edited().size();
        if ((int) (recipe.u() * n) != take.point().x() || (int) (recipe.v() * n) != take.point().y())
            throw new IllegalArgumentException("Requested coordinates outside the sample");
        return take;
    }

    private static void run(String[] args) throws IOException {
        System.load(Path.of(args[0]).toAbsolutePath().toString());
        var recipe = parse(Arrays.copyOfRange(args, 2, args.length));
        var take = renderRequest(recipe);
        String skipped = recipe.program().unused(recipe.setup());
        if (!skipped.isEmpty()) System.out.println("Unused here: " + skipped);
        Path directory = take.save(Path.of(args[1]), recipe.ev());
        if (args.length == 3) {
            for (String name : List.of("probe.csv", "key.csv", "edited.png", "original.png")) {
                if (Files.mismatch(Path.of(args[2]).resolve(name), directory.resolve(name)) != -1)
                    throw new IOException("Replay mismatch in " + name + ". Comparison in " + directory);
            }
            System.out.println("PASS replay, both images and both spectra identical");
        }
        System.out.println("Program SHA-256 " + recipe.program().code().fingerprint());
        System.out.println("Base linear RGB     " + take.reference().rgb());
        System.out.println("Edited linear RGB   " + take.point().rgb());
        System.out.println("Material comparison " + directory);
    }
}
