package dev.spectralgi.material;

import dev.spectralgi.api.PackFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Properties;
import javax.imageio.ImageIO;

import static dev.spectralgi.material.LabPreview.*;

/** A comparison is one setup, two programs and one position on both surfaces. */
record LabTake(Frame base, Frame edited, Probe reference, Probe point, Quality quality) {
    static final String EMPTY = "spectralgi 1\n";
    private static final Program BARE = Program.compile(EMPTY);

    static LabTake expose(Setup setup, Program program, Quality quality, LabTake previous, double u, double v) {
        int bands = program.bands(setup, quality.bands);
        Frame plain;
        if (previous != null && previous.base.setup().equals(setup) &&
                previous.base.size() == quality.size && previous.base.bands() == bands) {
            plain = previous.base;
        } else plain = render(setup, BARE, quality.size, bands);
        Frame result;
        if (previous != null && previous.base == plain && previous.edited.program().equals(program)) result = previous.edited;
        else if (program.code().isEmpty()) result = new Frame(setup, program, plain.size(), plain.bands(), plain.linear());
        else result = render(setup, program, quality.size, bands);
        int x = (int) (u * quality.size), y = (int) (v * quality.size);
        if (!result.valid(x, y)) x = y = quality.size / 2;
        return new LabTake(plain, result, plain.probe(x, y), result.probe(x, y), quality);
    }

    LabTake inspect(int x, int y) {
        return new LabTake(base, edited, base.probe(x, y), edited.probe(x, y), quality);
    }

    static Program load(List<Path> files) throws IOException {
        return Program.compile(PackFile.join(files));
    }

    static void writePack(Path path, Program program) throws IOException {
        Files.writeString(path, program.text(), StandardOpenOption.CREATE_NEW);
    }

    private static void png(Path path, Frame frame, int ev) throws IOException {
        try (var out = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)) {
            if (!ImageIO.write(frame.display(ev), "png", out)) throw new IOException("No PNG writer");
        }
    }

    private static void triplet(StringBuilder out, Probe p, int j) {
        for (int channel = 0; channel < 3; channel++) out.append(',').append(p.channel(channel, j));
    }

    Path save(Path folder, int ev) throws IOException {
        Files.createDirectories(folder);
        Path dest = Files.createTempDirectory(folder, "material-");
        png(dest.resolve("original.png"), base, ev);
        png(dest.resolve("edited.png"), edited, ev);
        writePack(dest.resolve("graphics.sgi"), edited.program());
        StringBuilder lamp = new StringBuilder("nm,power\n");
        StringBuilder data = new StringBuilder("nm,base_key,base_bsdf_cos,base_radiance,key,bsdf_cos,radiance\n");
        for (int j = 0; j < SAMPLES; j++) {
            lamp.append(FIRST + j).append(',').append(point.channel(0, j)).append('\n');
            data.append(FIRST + j);
            triplet(data, reference, j);
            triplet(data, point, j);
            data.append('\n');
        }
        Files.writeString(dest.resolve("key.csv"), lamp, StandardOpenOption.CREATE_NEW);
        Files.writeString(dest.resolve("probe.csv"), data, StandardOpenOption.CREATE_NEW);
        // The recipe is written last. A partial export is never offered as a complete comparison.
        Setup s = edited.setup();
        String recipe = String.join("\n",
                "format=SpectralGI.Material.1", "material=" + s.id(), "red=" + s.tint().r(),
                "green=" + s.tint().g(), "blue=" + s.tint().b(), "roughness=" + s.rough(),
                "water=" + s.water(), "pile=" + s.pile(), "grain=" + s.grain(),
                "azimuth=" + s.azimuth(), "altitude=" + s.altitude(), "fill=" + s.fill(),
                "plane=" + (s.plane() ? 1 : 0), "exposure_tenths=" + ev,
                "x=" + point.x(), "y=" + point.y(), "size=" + edited.size(), "bands=" + edited.bands(),
                "quality=" + quality.name(),
                "program=" + edited.program().code().fingerprint(), "base_rgb=" + reference.rgb(),
                "edited_rgb=" + point.rgb(), "");
        Files.writeString(dest.resolve("material.properties"), recipe, StandardOpenOption.CREATE_NEW);
        return dest;
    }

    record Recipe(Setup setup, Program program, Quality quality, int ev, double u, double v) {
        static Path folder(Path input) {
            if (Files.isDirectory(input)) return input;
            if (Files.isRegularFile(input) && input.getFileName().toString().equalsIgnoreCase("material.properties"))
                return input.toAbsolutePath().getParent();
            return null;
        }

        static Recipe read(Path directory) throws IOException {
            Properties data = new Properties();
            Path file = directory.resolve("material.properties");
            if (Files.size(file) > 8192) throw new IOException("Oversized recipe");
            try (var stream = Files.newBufferedReader(file)) { data.load(stream); }
            if (!"SpectralGI.Material.1".equals(data.getProperty("format"))) throw new IOException("Unknown recipe");
            var program = load(List.of(directory.resolve("graphics.sgi")));
            if (!program.code().fingerprint().equals(data.getProperty("program")))
                throw new IOException("The saved program changed. Open graphics.sgi separately to edit it.");
            var tint = new Tint(real(data, "red"), real(data, "green"), real(data, "blue"));
            int plane = number(data, "plane"), ev = number(data, "exposure_tenths");
            int size = number(data, "size"), bands = number(data, "bands");
            int x = number(data, "x"), y = number(data, "y");
            if (plane < 0 || plane > 1 || ev < -60 || ev > 60 || x < 0 || x >= size || y < 0 || y >= size)
                throw new IOException("Out of range recipe");
            Setup s = new Setup(number(data, "material"), tint, number(data, "roughness"), number(data, "water"),
                    number(data, "pile"), number(data, "grain"), number(data, "azimuth"), number(data, "altitude"),
                    plane != 0, number(data, "fill"));
            for (Quality q : Quality.values()) {
                if (q.name().equals(data.getProperty("quality")) && q.size == size && program.bands(s, q.bands) == bands)
                    return new Recipe(s, program, q, ev, (x + .5) / size, (y + .5) / size);
            }
            throw new IOException("Unknown preview quality");
        }

        private static float real(Properties p, String key) { return Float.parseFloat(p.getProperty(key, "NaN")); }
        private static int number(Properties p, String key) { return Integer.parseInt(p.getProperty(key)); }
    }
}
