import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.MaterialTexture;
import example.Celadon;
import example.LanternPool;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

/**
 * Compare four real captures with independent calls to both material providers.
 * Run with only the colour pack, then Celadon, Lantern Pool and both, in that order.
 * A fifth capture can contain both providers in a promoted atlas. Use the paper view.
 */
public final class VerifyGarden {
    record Tile(String id, int n, int[] colour) {}
    record Place(int x, int y) {}
    record Sample(Tile tile, Place point, int uses, int[] spec, int[] normal) {}

    static List<Tile> tiles(String file) throws Exception {
        var result = new ArrayList<Tile>();
        try (var pack = new ZipFile(file)) {
            for (var shade : List.of("cyan", "green", "blue", "white", "yellow", "orange")) {
                String id = "block/" + shade + "_terracotta";
                var e = pack.getEntry("assets/minecraft/textures/" + id + ".png");
                try (var stream = pack.getInputStream(e)) {
                    var image = ImageIO.read(stream);
                    int n = image.getWidth();
                    if (n != image.getHeight() || n < 32 || n > 1024)
                        throw new AssertionError("Unexpected tile size for " + id);
                    var rgba = image.getRGB(0, 0, n, n, null, 0, n);
                    for (int i = 0; i < rgba.length; ++i) {
                        int c = rgba[i];
                        rgba[i] = (c & 0xff00ff00) | (c & 255) << 16 | ((c >>> 16) & 255);
                    }
                    result.add(new Tile("minecraft:" + id, n, rgba));
                }
            }
        }
        return result;
    }

    // Entity rows need not be a multiple of the sprite size. The block tiles
    // used here are aligned at least to a 4-texel boundary in both layouts.
    static Place find(SceneSnapshot scene, Tile tile) {
        IntBuffer a = pixels(scene.atlas);
        int w = scene.atlasW, n = tile.n;
        for (int y = 0; y <= scene.atlasH-n; y += 4) {
            columns: for (int x = 0; x <= w-n; x += 4) {
                int base = y*w+x;
                if (a.get(base) != tile.colour[0]) continue;
                for (int v = 0; v < n; v++) {
                    for (int u = 0; u < n; u++) {
                        if (a.get(base+v*w+u) != tile.colour[v*n+u]) continue columns;
                    }
                }
                return new Place(x, y);
            }
        }
        return null;
    }

    static IntBuffer pixels(ByteBuffer map) {
        return map.duplicate().order(ByteOrder.LITTLE_ENDIAN).clear().asIntBuffer();
    }

    static int[] plane(ByteBuffer map, Place point, int w, int n) {
        IntBuffer p = pixels(map);
        int[] values = new int[n*n];
        for (int y = 0; y < n; y++) p.get((point.y+y)*w+point.x, values, y*n, n);
        return values;
    }

    static int uses(SceneSnapshot scene, Place point, int n) {
        int found = 0, h = scene.atlasUvRows == 0 ? scene.atlasH : scene.atlasUvRows;
        for (var section : scene.sections) {
            var q = section.quads();
            for (int face = 0; face < section.count()*100; face += 100) {
                float u = 0, v = 0;
                for (int i = face+12; i < face+96; i += 24) {
                    u += q.getFloat(i);
                    v += q.getFloat(i+4);
                }
                u = u*.25f*scene.atlasW-point.x;
                v = v*.25f*h-point.y;
                if (u >= 0 && v >= 0 && u < n && v < n) ++found;
            }
        }
        return found;
    }

    static List<Sample> read(String path, List<Tile> tiles, boolean streamed) throws Exception {
        var scene = SceneSnapshot.load(Path.of(path));
        if (scene.spec == null || scene.normal == null) throw new AssertionError("Missing material planes");
        List<Sample> result = new ArrayList<>();
        for (var tile : tiles) {
            var point = find(scene, tile);
            // Green is part of Kiln.zip and is deliberately absent from garden.txt.
            boolean placed = !tile.id.equals("minecraft:block/green_terracotta");
            if (point == null && streamed && !placed) continue;
            if (point == null) throw new AssertionError("Missing colour tile " + tile.id + " in " + path);
            int uses = uses(scene, point, tile.n);
            if (placed && uses == 0) throw new AssertionError("Unused tile " + tile.id + " in " + path);
            if (streamed && (scene.atlasUvRows <= 0 || point.y < scene.atlasUvRows))
                throw new AssertionError("Expected a promoted tile " + tile.id);
            result.add(new Sample(tile, point, uses,
                    plane(scene.spec, point, scene.atlasW, tile.n),
                    plane(scene.normal, point, scene.atlasW, tile.n)));
        }
        return result;
    }

    static void equal(String name, int[] expected, int[] actual) {
        int i = Arrays.mismatch(expected, actual);
        if (i >= 0) throw new AssertionError(name + " differs at " + i + ", expected "
                + Integer.toHexString(expected[i]) + ", got " + Integer.toHexString(actual[i]));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 && args.length != 6)
            throw new IllegalArgumentException("Kiln.zip base.sgscene celadon.sgscene lamps.sgscene both.sgscene [streamed.sgscene]");
        var palette = tiles(args[0]);
        var control = read(args[1], palette, false);
        var clay = new Celadon();
        var paper = new LanternPool();
        long checked = 0;
        for (int which = 2; which < args.length; ++which) {
            var current = read(args[which], palette, which == 5);
            for (var actual : current) {
                var t = actual.tile;
                var original = control.stream().filter(x -> x.tile == t).findFirst().orElseThrow();
                var map = new MaterialTexture(t.id, t.n, t.n, false, false,
                        t.colour, original.spec.clone(), original.normal.clone());
                var glaze = clay.materialGraph(t.id);
                var lamp = paper.materialGraph(t.id);
                if (glaze.isPresent() == lamp.isPresent()) throw new AssertionError("Expected one owner " + t.id);
                boolean edit = glaze.isPresent() ? which != 3 : which != 2;
                if (edit) {
                    glaze.or(() -> lamp).orElseThrow().bake(map);
                    if (Arrays.equals(map.specular(), original.spec))
                        throw new AssertionError("No optical change " + t.id);
                }
                String role = which == 2 ? "glaze" : which == 3 ? "paper" : which == 4 ? "both" : "streamed";
                String name = role + " " + t.id;
                equal(name + " specular", map.specular(), actual.spec);
                equal(name + " normals", map.normal(), actual.normal);
                checked += 3L*t.n*t.n;
                System.out.println(name + " " + t.n + " px, " + actual.uses + " faces, " + (edit ? "edited" : "unchanged"));
            }
        }
        System.out.println("PASS " + checked + " RGBA words for Kiln");
    }
}
