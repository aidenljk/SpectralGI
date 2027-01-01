import dev.spectralgi.FilmImage;
import dev.spectralgi.SceneSnapshot;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;

/** Develop raw films from adaptive.py under one camera, without denoising.
 * A group mean gives each normalized film equal weight regardless of throughput. */
public final class DevelopTrials {
    static float[] normalize(Path source, int count, double[] sum) throws IOException {
        int bytes = Math.multiplyExact(count, 16);
        if (Files.size(source) != bytes) throw new IOException("Unexpected film size: " + source);
        var in = ByteBuffer.wrap(Files.readAllBytes(source)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        if (in.remaining() != count * 4) throw new IOException("Film changed while reading: " + source);
        float n = in.get(3);
        if (!Float.isFinite(n) || n < 1 || n != Math.rint(n))
            throw new IOException("Invalid film weight: " + source);
        float[] rgb = new float[count * 3];
        for (int i = 0; i < count; ++i) {
            if (in.get(i * 4 + 3) != n) throw new IOException("Incomplete film: " + source);
            for (int c = 0; c < 3; ++c) {
                float x = in.get(i * 4 + c);
                if (!Float.isFinite(x)) throw new IOException("Non-finite film: " + source);
                rgb[i * 3 + c] = x / n;
                sum[i * 3 + c] += (double) x / n;
            }
        }
        return rgb;
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 5) throw new IllegalArgumentException(
                "Expected scene.sgscene width height new-directory seed.rgba [other-seed.rgba ...]");
        var view = SceneSnapshot.readView(Path.of(args[0]));
        int w = Integer.parseInt(args[1]), h = Integer.parseInt(args[2]);
        if (w < 1 || h < 1 || (long) w * h > Integer.MAX_VALUE / 16)
            throw new IllegalArgumentException("Invalid dimensions");
        var dir = Path.of(args[3]);
        var sources = new LinkedHashMap<String, Path>();
        var realPaths = new HashSet<Path>();
        for (int i = 4; i < args.length; ++i) {
            Path p = Path.of(args[i]);
            String file = p.getFileName().toString();
            if (!file.matches("(0|[1-9][0-9]*)[.]rgba") || !realPaths.add(p.toRealPath()))
                throw new IllegalArgumentException("Expected a unique numeric seed: " + p);
            String seed = file.substring(0, file.indexOf('.'));
            if (sources.putIfAbsent(seed, p) != null) throw new IllegalArgumentException("Duplicate seed " + seed);
        }
        var mean = new double[w * h * 3];
        // Check all films before publishing any print.
        var films = new LinkedHashMap<String, FilmImage>();
        for (var entry : sources.entrySet())
            films.put(entry.getKey(), new FilmImage(w, h, 3, normalize(entry.getValue(), w * h, mean)));
        Files.createDirectory(dir);
        for (var entry : films.entrySet())
            entry.getValue().savePng(dir.resolve(entry.getKey() + ".png"), view.exposure(), view.camera(), false);
        float[] pixels = new float[mean.length];
        for (int j = 0; j < mean.length; ++j) pixels[j] = (float) (mean[j] / sources.size());
        new FilmImage(w, h, 3, pixels).savePng(dir.resolve("mean.png"), view.exposure(), view.camera(), false);
        System.out.printf(Locale.ROOT, "%dx%d exposure %.8g films %d%n", w, h, view.exposure(), sources.size());
    }
}
