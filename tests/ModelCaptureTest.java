package dev.spectralgi;

import dev.spectralgi.api.ModelSurface.Metal;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Audit the disposable tools/qa/cabinet.py recordings, with stock textures and no extensions. */
public final class ModelCaptureTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static SceneSnapshot.Section inspect(Path root, String name, int count, int latches,
                                                  int bells, int wood, int mattress) throws Exception {
        var scene = SceneSnapshot.load(root.resolve("out/" + name + ".sgscene"));
        var models = scene.sections.stream().filter(s -> s.y() >= 8192).toList();
        check(models.size() == (count == 0 ? 0 : 1), name + " unexpected model sections");
        if (count == 0) return null;
        var model = models.getFirst();
        check(model.count() == count, name + " model quads " + model.count());
        check(scene.atlasUvRows > 0 && scene.atlasUvRows < scene.atlasH, name + " missing atlas");
        var q = model.quads().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        ModelPalette.Selector standard = (id, part, current) -> current;
        var bed = ModelPalette.select("minecraft:red_bed", standard);
        int box = ModelPalette.select("minecraft:chest", standard).small();
        int bell = ModelPalette.select("minecraft:bell", standard).body();
        check(bell >>> 24 == Metal.GOLD.id() + 8, "bell metal");
        for (int i = 0; i < count; i++) {
            int at = TerrainCodec.QUAD_BYTES * i;
            int material = q.getInt(at + 96);
            if (material == box) latches--;
            if (material == bell) bells--;
            if (material == bed.small()) wood--;
            if (material == bed.body()) mattress--;
            for (int corner = at; corner < at + 96; corner += 24) {
                float u = q.getFloat(corner + 12), v = q.getFloat(corner + 16);
                check(u >= 0 && u <= 1 && v >= 0 && v * scene.atlasUvRows <= scene.atlasH, name + " UV bounds");
                check(material == bell ? v <= 1 : v >= 1, name + " wrong atlas for " + Integer.toHexString(material));
            }
        }
        check(latches == 0 && bells == 0 && wood == 0 && mattress == 0,
                name + " missing faces iron/gold/wood/cotton " + latches + "/" + bells + "/" + wood + "/" + mattress);
        return model;
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        inspect(root, "sprites/props", 0, 0, 0, 0, 0);
        inspect(root, "furniture/props", 142, 18, 12, 48, 12);
        inspect(root, "changed/props", 84, 12, 0, 36, 12);
        inspect(root, "cleared/props", 0, 0, 0, 0, 0);
        inspect(root, "stores/props", 3600, 0, 0, 0, 0);
        var start = inspect(root, "slide/start", 142, 18, 12, 48, 12);
        for (String time : List.of("middle", "end")) {
            var later = inspect(root, "slide/" + time, 142, 18, 12, 48, 12);
            check(start.equals(later), "stationary mesh changed during slide at " + time);
        }
        var counts = new ArrayList<Integer>();
        var entry = Pattern.compile("block models (\\d+) .*replaced world draws (\\d+)");
        for (String line : Files.readAllLines(root.resolve("film.log"))) {
            var match = entry.matcher(line);
            if (!match.find()) continue;
            check(match.group(1).equals(match.group(2)), "raster suppression mismatch " + line);
            counts.add(Integer.valueOf(match.group(1)));
        }
        check(counts.equals(List.of(0, 0, 8, 8, 8, 8, 0, 0, 8, 8, 5, 5, 0, 0, 128, 128, 16, 0, 128)),
                "visible models " + counts);
        System.out.println("PASS furniture, atlas, finishes, stable motion, removal, live limits and photo coverage");
    }
}
