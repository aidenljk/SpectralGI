package dev.spectralgi.desk;

import dev.spectralgi.FilmImage;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.PackFile;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;

/** Read only local films. A render receipt supplies values, never paths or executable code. */
final class FilmTake {
    enum Layer {
        COMPOSITE("composite.exr"), CLEAN("denoised.exr"), RAW("beauty.exr"), FILE("");
        final String file;
        Layer(String file) { this.file = file; }
    }
    record Post(Path path, GraphicsProgram program) {
        static Post read(Path path, FilmTake take) throws IOException {
            var code = GraphicsProgram.compile(PackFile.join(List.of(path)));
            if (!code.stages().equals(Set.of(GraphicsProgram.Stage.POST))) {
                // A mixed pack may restore the original display stage only if it matches the receipt.
                // FilmImage runs the display operation on an existing plane. It never retraces a path.
                String recorded = take.receipt.get("graphics_sha256");
                if (!code.fingerprint().equals(recorded)) {
                    var merged = GraphicsProgram.embedded(take.camera).overlay(code);
                    if (!merged.fingerprint().equals(recorded))
                        throw new IOException("Select the original matching pack or a post-only pack.");
                    code = merged;
                }
                if (!code.stages().contains(GraphicsProgram.Stage.POST))
                    throw new IOException("This program has no post stage");
            }
            return new Post(path.toAbsolutePath().normalize(), code);
        }
    }
    record Settings(Layer layer, int steps, boolean look, boolean perceptual, boolean useRecorded, Post post) {
        double ev() { return steps / 12.; }
    }
    record Plane(FilmTake take, Layer layer, FilmImage image, FrameStats stats) {}
    record Proof(Plane plane, Settings settings, float exposure, BufferedImage display, FrameStats.Display stats) {
        FrameStats.Match match() { return stats.match(); }
    }

    private static final Pattern JOB = Pattern.compile("([a-zA-Z0-9_-]+)-\\d{3,}");
    private static final int MAX_RECEIPT = 1024 * 1024;
    private final EnumMap<Layer, Path> layers = new EnumMap<>(Layer.class);
    private final Map<String, String> receipt;
    private final float[] camera;
    private GraphicsProgram program;
    private final Path unverified;
    private boolean triedLegacy, recovered;
    private final float baseGain;
    private final boolean missingPost, externalDisplay;
    final Path input;
    final Path view;
    final Settings original;
    private BufferedImage reference;
    private FilmImage water;

    private FilmImage waterGuide(GraphicsProgram code) throws IOException {
        if (!code.readsWaterPath() || layers.containsKey(Layer.FILE)) return null;
        if (water == null && present("water-path.exr")) water = FilmImage.waterPath(input.resolveSibling("water-path.exr"));
        return water;
    }

    static FilmTake open(Path input) throws IOException { return open(input, null); }

    static FilmTake open(Path input, Path view) throws IOException {
        if (input == null) throw new IOException("Select a finished render or RGB EXR");
        Path file = input.toAbsolutePath().normalize();
        if (file.getFileName() == null) throw new IOException("Choose a film, not a drive");
        if (Files.isDirectory(file)) file = file.resolve("render.txt");
        if (!Files.isRegularFile(file)) throw new IOException("Missing file " + file);
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean related = name.equals("render.txt") || name.equals("final.png")
                || List.of("composite.exr", "denoised.exr", "beauty.exr").contains(name);
        Path receipt = file.resolveSibling("render.txt");
        if (related && Files.isRegularFile(receipt)) {
            Layer selected = null;
            for (var k : Layer.values()) if (name.equals(k.file)) selected = k;
            return new FilmTake(receipt, selected, view);
        }
        if (!name.endsWith(".exr")) throw new IOException("Choose a finished render or a SpectralGI RGB EXR");
        return new FilmTake(file, Layer.FILE, view);
    }

    private FilmTake(Path file, Layer selected, Path explicitView) throws IOException {
        input = file;
        boolean single = selected == Layer.FILE;
        receipt = single ? Map.of() : readReceipt(file);
        if (single) layers.put(Layer.FILE, file);
        else for (Layer k : List.of(Layer.COMPOSITE, Layer.CLEAN, Layer.RAW)) {
            if (present(k.file)) layers.put(k, file.resolveSibling(k.file));
            else if (selected == null && layers.isEmpty() && receipt.containsKey("bytes." + k.file))
                throw new IOException("Missing or incomplete " + k.file + ". Open a surviving EXR explicitly.");
        }
        if (layers.isEmpty() || selected != null && !layers.containsKey(selected))
            throw new IOException("No complete RGB film for this selection. Open the raw EXR or wait for the take to finish.");
        if (selected == null) selected = layers.keySet().iterator().next();

        // Optional companion files of tools/stills.py. A relocated take is still readable on its own.
        Path companion = single ? null : companionRoot(file);
        Path adjacent = null, carried = null;
        if (companion != null) {
            String key = file.getParent().getFileName().toString().replaceFirst("-\\d+$", "");
            Path scene = companion.resolve("scenes").resolve(key + ".sgscene");
            Path pack = companion.resolve("inputs").resolve(key + "-pack.sgi");
            if (Files.isRegularFile(scene)) adjacent = scene;
            if (Files.isRegularFile(pack)) carried = pack;
        }
        view = explicitView == null ? adjacent : explicitView.toAbsolutePath().normalize();
        SceneSnapshot.View v = view == null ? null : SceneSnapshot.readView(view);
        float gain = v == null ? 1 : v.exposure();
        if (receipt.containsKey("exposure")) {
            try { gain = Float.parseFloat(receipt.get("exposure")); }
            catch (NumberFormatException e) { throw new IOException("Invalid film exposure", e); }
        }
        if (!Float.isFinite(gain) || gain < 0) throw new IOException("Invalid film exposure");
        baseGain = gain;
        camera = v == null ? new float[32] : v.camera();
        var captured = GraphicsProgram.embedded(camera);
        String wanted = receipt.get("graphics_sha256");
        if (carried != null && wanted != null) {
            try {
                var external = GraphicsProgram.compile(PackFile.join(List.of(carried)));
                var merged = captured.overlay(external);
                if (wanted.equals(merged.fingerprint())) captured = merged;
                else if (wanted.equals(external.fingerprint())) captured = external;
            } catch (IOException | IllegalArgumentException ignored) {
                // Leave a matching embedded stage in place. Otherwise report a missing post stage below.
            }
        }
        boolean matched = single || (wanted == null ? captured.isEmpty() : wanted.equals(captured.fingerprint()));
        program = matched ? captured : GraphicsProgram.EMPTY;
        unverified = wanted == null && !single && !receipt.containsKey("graphics_stages") ? carried : null;
        boolean expect = List.of(receipt.getOrDefault("graphics_stages", "").split(",")).contains("post");
        externalDisplay = !receipt.getOrDefault("png_shader_pack", "none").equals("none");
        missingPost = expect && !program.stages().contains(GraphicsProgram.Stage.POST);
        boolean perceptual = receipt.containsKey("png_display")
                ? receipt.get("png_display").startsWith("Oklab") : Environment.hasPerceptualDisplay(camera);
        boolean look = receipt.getOrDefault("png_light_look", "off").startsWith("on");
        original = new Settings(selected, 0, look, perceptual, true, null);
    }

    private static Path companionRoot(Path receipt) {
        Path dir = receipt.getParent();
        if (dir == null || dir.getFileName() == null || !JOB.matcher(dir.getFileName().toString()).matches()) return null;
        dir = dir.getParent();
        if (dir == null || !dir.endsWith("renders")) return null;
        dir = dir.getParent();
        if (dir == null || !dir.endsWith("spectralgi")) return null;
        dir = dir.getParent();
        if (dir == null || dir.getFileName() == null || !dir.getFileName().toString().endsWith("-output")) return null;
        return dir.getParent();
    }

    private static Map<String,String> readReceipt(Path path) throws IOException {
        var result = new HashMap<String,String>();
        try (var in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(MAX_RECEIPT + 1);
            if (bytes.length == 0 || bytes.length > MAX_RECEIPT) throw new IOException("Invalid render receipt");
            for (String line : new String(bytes, StandardCharsets.UTF_8).split("\\R")) {
                int i = line.indexOf('=');
                if (i < 1) continue;
                String k = line.substring(0, i);
                if (result.put(k, line.substring(i + 1)) != null)
                    throw new IOException("Duplicate render field " + k);
            }
        }
        if (!result.containsKey("resolution")) throw new IOException("Unknown render receipt");
        return Map.copyOf(result);
    }

    private boolean present(String asset) throws IOException {
        Path path = input.resolveSibling(asset);
        if (!Files.isRegularFile(path)) return false;
        String length = receipt.get("bytes." + asset);
        if (length == null) return receipt.keySet().stream().noneMatch(k -> k.startsWith("bytes."));
        return length.equals(Long.toString(Files.size(path)));
    }

    List<Layer> layers() { return List.copyOf(layers.keySet()); }
    Path path(Layer layer) { return layers.get(layer); }
    boolean missingPost() { return missingPost || unverified != null && !recovered; }
    boolean recovered() { return recovered; }
    boolean externalDisplay() { return externalDisplay; }
    boolean hasPost() { return program.stages().contains(GraphicsProgram.Stage.POST); }
    String postId(Settings s) {
        if (s.post() != null) return s.post().program().fingerprint();
        if (!s.useRecorded()) return "none";
        if (hasPost()) return program.fingerprint();
        return missingPost() ? "unavailable" : "none";
    }

    float exposure(int steps) {
        if (steps < -96 || steps > 96) throw new IllegalArgumentException("Exposure range is -8 to 8 EV");
        float value = (float)(baseGain * Math.pow(2., steps / 12.));
        if (!Float.isFinite(value)) throw new IllegalArgumentException("Exposure overflow");
        return value;
    }
    BufferedImage reference() { return reference; }
    Path reopen() { return input.getFileName().toString().equalsIgnoreCase("render.txt")
            && original.layer() != layers.keySet().iterator().next() ? path(original.layer()) : input; }

    String title() {
        Path p = input.getFileName();
        if (p.toString().equalsIgnoreCase("render.txt")) {
            Path dir = input.getParent().getFileName();
            if (dir != null) p = dir;
        }
        return p.toString();
    }

    Plane read(Layer selection) throws IOException {
        Path path = layers.get(selection);
        if (path == null) throw new IOException("Missing requested layer");
        FilmImage rgb = FilmImage.rgb(path);
        String resolution = receipt.get("resolution");
        if (resolution != null && !resolution.equals(rgb.width() + "x" + rgb.height()))
            throw new IOException("Film dimensions do not match render.txt");
        if (selection != Layer.FILE && reference == null && present("final.png")) {
            try (var in = ImageIO.createImageInputStream(input.resolveSibling("final.png").toFile())) {
                if (in == null) throw new IOException("Cannot read final.png");
                var decoder = ImageIO.getImageReadersByFormatName("PNG").next();
                try {
                    decoder.setInput(in, true, true);
                    if (decoder.getWidth(0) != rgb.width() || decoder.getHeight(0) != rgb.height())
                        throw new IOException("Reference dimensions do not match the film");
                    reference = decoder.read(0);
                } finally { decoder.dispose(); }
            }
        }
        if (reference != null && (reference.getWidth() != rgb.width() || reference.getHeight() != rgb.height()))
            throw new IOException("Dimensions differ between film layers");
        return new Plane(this, selection, rgb, FrameStats.of(rgb));
    }

    Proof develop(Plane previous, Settings s) throws IOException {
        Plane plane = previous != null && previous.take() == this && previous.layer() == s.layer()
                ? previous : read(s.layer());
        // Early queues stored an adjacent pack without a fingerprint. Test it only against the
        // original display of the highest-priority layer. A mismatch cannot affect the working grade.
        if (!triedLegacy && unverified != null && reference != null && s.layer() == layers.keySet().iterator().next()) {
            triedLegacy = true;
            GraphicsProgram candidate;
            try {
                candidate = GraphicsProgram.embedded(camera).overlay(
                        GraphicsProgram.compile(PackFile.join(List.of(unverified))));
            } catch (IOException | IllegalArgumentException ignored) { candidate = GraphicsProgram.EMPTY; }
            if (candidate.stages().contains(GraphicsProgram.Stage.POST)) {
                float[] recorded = Environment.from(candidate.apply(camera))
                        .perceptualDisplay(original.perceptual()).snapshot();
                var png = plane.image().develop(baseGain, recorded, original.look(), waterGuide(candidate));
                FrameStats.Display test = FrameStats.inspect(reference, png, true);
                if (test.match().changed() == 0) {
                    program = candidate;
                    recovered = true;
                    if (s.equals(original)) return new Proof(plane, s, baseGain, png, test);
                }
            }
        }
        var code = s.useRecorded() ? program : GraphicsProgram.EMPTY;
        if (s.post() != null) code = code.overlay(s.post().program());
        float[] settings = Environment.from(code.apply(camera)).perceptualDisplay(s.perceptual()).snapshot();
        float gain = exposure(s.steps());
        BufferedImage display = plane.image().develop(gain, settings, s.look(), waterGuide(code));
        return new Proof(plane, s, gain, display, FrameStats.inspect(reference,display,true));
    }
}
