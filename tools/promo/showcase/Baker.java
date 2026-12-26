import dev.spectralgi.BlockMaterial;
import java.awt.image.BufferedImage;
import java.io.*;
import dev.spectralgi.Contacts;
import dev.spectralgi.SceneSnapshot;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import javax.imageio.ImageIO;

/**
 * Headless block baking: the game's JSON block models (client jar) -> the packed section quads of a SpectralGI scene
 * (SectionMesh layout: 4 x (position, uv, colour) + material word, 100 bytes), on the block atlas (colour + PBR) of a
 * scene captured in the game. Sprites are found in that atlas by their pixels. Replicates what the game does at
 * capture time: vanilla's face vertex order and UVs, face culling, fluid faces (inset .001), biome tints, material
 * words (BlockMaterial), shared transmissive faces (Contacts) and the medium around emissive faces (EmitterMedia).
 */
final class Baker implements AutoCloseable {
    static final int QUAD = 100;
    final ZipFile jar;
    final int atlasW, atlasRows;
    final ByteBuffer atlas;
    final SceneSnapshot reference;                 // the captured SceneSnapshot whose atlases are reused
    final Map<String, int[]> sprites = new HashMap<>();      // sprite name -> x, y, w, h (atlas pixels)
    final Map<String, Boolean> spriteAlpha = new HashMap<>(); // has transparent texels
    int grass = 0x91BD59, foliage = 0x77AB2F, water = 0x3F76E4;
    final Set<String> warned = new HashSet<>();

    Baker(Path clientJar, Path referenceScene) throws IOException {
        reference = SceneSnapshot.load(referenceScene);
        atlasW = reference.atlasW;
        atlasRows = reference.atlasUvRows > 0 ? reference.atlasUvRows : reference.atlasH;
        atlas = reference.atlas.duplicate().order(ByteOrder.nativeOrder());
        jar = new ZipFile(clientJar.toFile());
        try {
            findSprites();
        } catch (IOException | RuntimeException bad) {
            close();
            throw bad;
        }
    }

    @Override public void close() throws IOException { jar.close(); }

    // ------------------------------------------------------------------ atlas
    static int argb(BufferedImage im, int x, int y) {
        var r = im.getRaster(); int bands = r.getNumBands();
        if (im.getColorModel() instanceof java.awt.image.IndexColorModel) return im.getRGB(x, y);
        if (bands <= 2) { int g = r.getSample(x, y, 0), a = bands == 2 ? r.getSample(x, y, 1) : 255; return a << 24 | g << 16 | g << 8 | g; }
        return im.getRGB(x, y);
    }
    private int atlasArgb(int x, int y) {
        int o = 4 * (y * atlasW + x);
        return (atlas.get(o + 3) & 255) << 24 | (atlas.get(o) & 255) << 16 | (atlas.get(o + 1) & 255) << 8 | (atlas.get(o + 2) & 255);
    }
    private long tileHash(int x0, int y0, int w, java.util.function.IntBinaryOperator px) {
        long h = 1469598103934665603L;
        for (int y = 0; y < w; ++y) for (int x = 0; x < w; ++x) {
            int p = px.applyAsInt(x0 + x, y0 + y);
            // Sodium can replace transparent leaf pixels with RGB padding
            // and alpha 1/255. Their colour is undefined for sprite lookup.
            if ((p >>> 24) <= 1) p = 0;
            h = (h ^ p) * 1099511628211L;
        }
        return h;
    }

    private void findSprites() throws IOException {
        Map<Long, int[]> cells16 = new HashMap<>(), cells32 = new HashMap<>();
        for (int y = 0; y + 16 <= atlasRows; y += 16) for (int x = 0; x + 16 <= atlasW; x += 16) {
            cells16.putIfAbsent(tileHash(x, y, 16, this::atlasArgb), new int[]{x, y});
            if (x % 32 == 0 && y % 32 == 0 && y + 32 <= atlasRows) cells32.putIfAbsent(tileHash(x, y, 32, this::atlasArgb), new int[]{x, y});
        }
        List<String> fallback = new ArrayList<>();
        for (var e : Collections.list(jar.entries())) {
            String n = e.getName();
            if (!n.startsWith("assets/minecraft/textures/block/") || !n.endsWith(".png")) continue;
            String name = n.substring(32, n.length() - 4);
            BufferedImage im;
            try (var stream = jar.getInputStream(e)) { im = ImageIO.read(stream); }
            int w = im.getWidth();
            if (w != 16 && w != 32) continue;
            int[] at = null;
            for (int f = 0; f * w < im.getHeight() && at == null; ++f) {
                final int fy = f * w;
                at = (w == 16 ? cells16 : cells32).get(tileHash(0, 0, w, (x, y) -> argb(im, x, fy + y)));
            }
            if (at == null) at = nearest(im, w);
            if (at == null) { fallback.add(name); continue; }
            sprites.put(name, new int[]{at[0], at[1], w, w});
            boolean alpha = false;
            for (int y = 0; y < w && !alpha; ++y) for (int x = 0; x < w; ++x) if ((atlasArgb(at[0] + x, at[1] + y) >>> 24) < 255) { alpha = true; break; }
            spriteAlpha.put(name, alpha);
        }
        if (!fallback.isEmpty()) System.out.println("Baker: sprites not found in the atlas: " + fallback);
    }

    /** interpolated animations: the atlas frame closest to any of the texture's frames */
    private int[] nearest(BufferedImage im, int w) {
        long best = Long.MAX_VALUE; int[] at = null;
        for (int y = 0; y + w <= atlasRows; y += w) for (int x = 0; x + w <= atlasW; x += w)
            for (int f = 0; f * w < im.getHeight(); ++f) {
                long d = 0;
                for (int j = 0; j < w && d < best; ++j) for (int i = 0; i < w; ++i) {
                    int p = argb(im, i, f * w + j), q = atlasArgb(x + i, y + j);
                    for (int c = 0; c < 32; c += 8) { int dd = ((p >>> c) & 255) - ((q >>> c) & 255); d += dd * dd; }
                }
                if (d < best) { best = d; at = new int[]{x, y}; }
            }
        return best < 300L * w * w ? at : null;
    }

    // ------------------------------------------------------------------ models
    private final Map<String, Map<String, Object>> stateFiles = new HashMap<>();
    private final Map<String, Model> models = new HashMap<>();

    private String text(String path) throws IOException {
        ZipEntry e = jar.getEntry(path);
        if (e == null) return null;
        try (InputStream in = jar.getInputStream(e)) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); }
    }

    record Face(float[] uv, String texture, String cull, int rotation, int tint) {}
    record Element(float[] from, float[] to, String axis, float angle, float[] origin, boolean rescale, Map<String, Face> faces) {}
    record Model(List<Element> elements, Map<String, String> textures) {}

    private static String strip(String id) {
        if (id.startsWith("minecraft:")) id = id.substring(10);
        return id;
    }

    Model model(String id) throws IOException {
        id = strip(id);
        Model m = models.get(id);
        if (m != null) return m;
        String t = text("assets/minecraft/models/" + id + ".json");
        if (t == null) { models.put(id, new Model(List.of(), Map.of())); return models.get(id); }
        Map<String, Object> j = Json.obj(Json.parse(t));
        Model parent = j.containsKey("parent") ? model((String) j.get("parent")) : new Model(List.of(), Map.of());
        Map<String, String> tex = new HashMap<>(parent.textures());
        if (j.containsKey("textures")) for (var e : Json.obj(j.get("textures")).entrySet()) tex.put(e.getKey(), (String) e.getValue());
        List<Element> els = parent.elements();
        if (j.containsKey("elements")) {
            els = new ArrayList<>();
            for (Object o : Json.arr(j.get("elements"))) {
                Map<String, Object> e = Json.obj(o);
                float[] from = vec(e.get("from")), to = vec(e.get("to"));
                String axis = null; float angle = 0; float[] origin = {8, 8, 8}; boolean rescale = false;
                if (e.containsKey("rotation")) {
                    Map<String, Object> r = Json.obj(e.get("rotation"));
                    axis = (String) r.get("axis"); angle = Json.num(r.get("angle"), 0); origin = vec(r.get("origin"));
                    rescale = Boolean.TRUE.equals(r.get("rescale"));
                }
                Map<String, Face> faces = new LinkedHashMap<>();
                for (var fe : Json.obj(e.get("faces")).entrySet()) {
                    Map<String, Object> f = Json.obj(fe.getValue());
                    float[] uv = f.containsKey("uv") ? vec(f.get("uv")) : null;
                    faces.put(fe.getKey(), new Face(uv, (String) f.get("texture"), (String) f.get("cullface"),
                            (int) Json.num(f.get("rotation"), 0), (int) Json.num(f.get("tintindex"), -1)));
                }
                els.add(new Element(from, to, axis, angle, origin, rescale, faces));
            }
        }
        m = new Model(els, tex);
        models.put(id, m);
        return m;
    }

    private static float[] vec(Object o) {
        List<Object> l = Json.arr(o);
        float[] v = new float[l.size()];
        for (int i = 0; i < v.length; ++i) v[i] = ((Double) l.get(i)).floatValue();
        return v;
    }

    String resolve(Model m, String ref) {
        for (int guard = 0; ref != null && ref.startsWith("#") && guard < 16; ++guard) ref = m.textures().get(ref.substring(1));
        if (ref == null) return null;
        ref = strip(ref);
        return ref.startsWith("block/") ? ref.substring(6) : ref;
    }

    // ------------------------------------------------------------------ block states
    record Part(String model, int x, int y, boolean uvlock) {}

    static Map<String, String> props(String state) {
        Map<String, String> p = new HashMap<>();
        int b = state.indexOf('[');
        if (b < 0) return p;
        for (String kv : state.substring(b + 1, state.lastIndexOf(']')).split(",")) {
            String[] f = kv.split("=");
            if (f.length == 2) p.put(f[0].trim(), f[1].trim());
        }
        return p;
    }

    private static final Map<String, String> DEFAULTS = Map.ofEntries(
            Map.entry("shape", "straight"), Map.entry("half", "bottom"), Map.entry("type", "bottom"), Map.entry("axis", "y"),
            Map.entry("facing", "north"), Map.entry("hanging", "false"), Map.entry("open", "false"), Map.entry("powered", "false"),
            Map.entry("waterlogged", "false"), Map.entry("lit", "true"), Map.entry("snowy", "false"), Map.entry("attached", "false"),
            Map.entry("face", "floor"), Map.entry("signal_fire", "false"), Map.entry("bottom", "false"), Map.entry("up", "false"),
            Map.entry("north", "false"), Map.entry("south", "false"), Map.entry("east", "false"), Map.entry("west", "false"),
            Map.entry("in_wall", "false"), Map.entry("hinge", "left"), Map.entry("age", "0"), Map.entry("level", "0"),
            Map.entry("pickles", "1"), Map.entry("candles", "1"), Map.entry("thickness", "tip"), Map.entry("vertical_direction", "down"),
            Map.entry("tilt", "none"), Map.entry("flower_amount", "1"), Map.entry("segment_amount", "1"), Map.entry("leaves", "none"),
            Map.entry("stage", "0"), Map.entry("distance", "7"), Map.entry("persistent", "true"), Map.entry("berries", "false"),
            Map.entry("orientation", "north_up"), Map.entry("rotation", "0"));

    private boolean matches(String condition, Map<String, String> p) {
        if (condition.isEmpty() || condition.equals("normal")) return true;
        for (String kv : condition.split(",")) {
            String[] f = kv.split("=");
            String want = f[1], have = p.getOrDefault(f[0], DEFAULTS.get(f[0]));
            if (have == null) continue;
            if (!Arrays.asList(want.split("\\|")).contains(have)) return false;
        }
        return true;
    }

    private boolean when(Object w, Map<String, String> p) {
        if (w == null) return true;
        Map<String, Object> m = Json.obj(w);
        if (m.containsKey("OR")) { for (Object o : Json.arr(m.get("OR"))) if (when(o, p)) return true; return false; }
        if (m.containsKey("AND")) { for (Object o : Json.arr(m.get("AND"))) if (!when(o, p)) return false; return true; }
        for (var e : m.entrySet()) {
            String have = p.getOrDefault(e.getKey(), DEFAULTS.get(e.getKey()));
            if (have == null || !Arrays.asList(String.valueOf(e.getValue()).split("\\|")).contains(have)) return false;
        }
        return true;
    }

    private Part part(Object o, long seed) {
        if (o instanceof List<?> l) {   // weighted random variants (vanilla: random per position)
            float total = 0;
            for (Object v : l) total += Json.num(Json.obj(v).get("weight"), 1);
            float r = (float)((seed >>> 11) % 100000) / 100000f * total;
            for (Object v : l) { r -= Json.num(Json.obj(v).get("weight"), 1); if (r < 0) return part(v, seed); }
            return part(l.get(0), seed);
        }
        Map<String, Object> v = Json.obj(o);
        return new Part((String) v.get("model"), (int) Json.num(v.get("x"), 0), (int) Json.num(v.get("y"), 0), Boolean.TRUE.equals(v.get("uvlock")));
    }

    List<Part> parts(String state, long seed) throws IOException {
        String name = Voxel.base(state);
        Map<String, Object> f = stateFiles.get(name);
        if (f == null && !stateFiles.containsKey(name)) {
            String t = text("assets/minecraft/blockstates/" + name + ".json");
            f = t == null ? null : Json.obj(Json.parse(t));
            stateFiles.put(name, f);
        }
        if (f == null) { if (warned.add(name)) System.out.println("Baker: no block state file for " + name); return List.of(); }
        Map<String, String> p = props(state);
        List<Part> out = new ArrayList<>();
        if (f.containsKey("variants")) {
            for (var e : Json.obj(f.get("variants")).entrySet())
                if (matches(e.getKey(), p)) { out.add(part(e.getValue(), seed)); break; }
        } else if (f.containsKey("multipart")) {
            for (Object o : Json.arr(f.get("multipart"))) {
                Map<String, Object> c = Json.obj(o);
                if (when(c.get("when"), p)) out.add(part(c.get("apply"), seed));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ geometry helpers
    static final String[] DIRS = {"down", "up", "north", "south", "west", "east"};
    static final int[][] NORMAL = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};
    static int dirIndex(String d) { for (int i = 0; i < 6; ++i) if (DIRS[i].equals(d)) return i; return -1; }

    /** vanilla CubeFace corner order: per face, 4 corners as (x from/to, y from/to, z from/to) picks: 0 = min, 1 = max */
    static final int[][][] CORNERS = {
            {{0, 0, 1}, {0, 0, 0}, {1, 0, 0}, {1, 0, 1}},   // down
            {{0, 1, 0}, {0, 1, 1}, {1, 1, 1}, {1, 1, 0}},   // up
            {{1, 1, 0}, {1, 0, 0}, {0, 0, 0}, {0, 1, 0}},   // north
            {{0, 1, 1}, {0, 0, 1}, {1, 0, 1}, {1, 1, 1}},   // south
            {{0, 1, 0}, {0, 0, 0}, {0, 0, 1}, {0, 1, 1}},   // west
            {{1, 1, 1}, {1, 0, 1}, {1, 0, 0}, {1, 1, 0}}};  // east

    static float[] defaultUv(int dir, float[] f, float[] t) {
        return switch (dir) {
            case 0 -> new float[]{f[0], 16 - t[2], t[0], 16 - f[2]};
            case 1 -> new float[]{f[0], f[2], t[0], t[2]};
            case 2 -> new float[]{16 - t[0], 16 - t[1], 16 - f[0], 16 - f[1]};
            case 3 -> new float[]{f[0], 16 - t[1], t[0], 16 - f[1]};
            case 4 -> new float[]{f[2], 16 - t[1], t[2], 16 - f[1]};
            default -> new float[]{16 - t[2], 16 - t[1], 16 - f[2], 16 - f[1]};
        };
    }

    /** rotation about the block centre: x then y degrees (vanilla ModelRotation: rotateYXZ(-y, -x, 0)) */
    static float[] rotateBlock(float[] p, int rx, int ry) {
        double x = p[0] - .5, y = p[1] - .5, z = p[2] - .5;
        double a = Math.toRadians(-rx), c = Math.cos(a), s = Math.sin(a);
        double y2 = y * c - z * s, z2 = y * s + z * c; y = y2; z = z2;
        double b = Math.toRadians(-ry); c = Math.cos(b); s = Math.sin(b);
        double x2 = x * c + z * s; z2 = -x * s + z * c; x = x2; z = z2;
        return new float[]{(float)(Math.round((x + .5) * 1e5) / 1e5), (float)(Math.round((y + .5) * 1e5) / 1e5), (float)(Math.round((z + .5) * 1e5) / 1e5)};
    }
    static int rotateDir(int d, int rx, int ry) {
        float[] n = rotateBlock(new float[]{.5f + NORMAL[d][0], .5f + NORMAL[d][1], .5f + NORMAL[d][2]}, rx, ry);
        int bx = Math.round(n[0] - .5f), by = Math.round(n[1] - .5f), bz = Math.round(n[2] - .5f);
        for (int i = 0; i < 6; ++i) if (NORMAL[i][0] == bx && NORMAL[i][1] == by && NORMAL[i][2] == bz) return i;
        return d;
    }

    // ------------------------------------------------------------------ block classes
    static final Set<String> TRANSLUCENT_SAME = Set.of("glass", "tinted_glass", "ice", "slime_block", "honey_block");
    boolean translucent(String name) {
        return name.endsWith("stained_glass") || name.endsWith("stained_glass_pane") || name.equals("ice") || name.equals("tinted_glass")
                || name.equals("slime_block") || name.equals("honey_block") || name.equals("water");
    }
    private final Map<String, Boolean> opaqueCache = new HashMap<>();
    /** occludes its neighbours' faces: a full cube in the solid layer */
    boolean opaque(String state) throws IOException {
        if (state == null) return false;
        Boolean b = opaqueCache.get(state);
        if (b != null) return b;
        String name = Voxel.base(state);
        boolean full = false;
        if (!translucent(name) && !name.endsWith("_leaves") && !name.equals("glass") && !name.equals("barrier") && !name.equals("water")) {
            List<Part> ps = parts(state, 0);
            if (ps.size() == 1) {
                Model m = model(ps.get(0).model());
                if (m.elements().size() == 1) {
                    Element e = m.elements().get(0);
                    full = e.from()[0] == 0 && e.from()[1] == 0 && e.from()[2] == 0 && e.to()[0] == 16 && e.to()[1] == 16 && e.to()[2] == 16
                            && e.faces().size() == 6;
                    if (full) for (Face f : e.faces().values()) { String s = resolve(m, f.texture()); if (s == null || Boolean.TRUE.equals(spriteAlpha.get(s))) full = false; }
                }
            }
        }
        opaqueCache.put(state, full);
        return full;
    }

    // The six boundary silhouettes of one state in world orientation.
    // Represent a face with one bit per 1/16 by 1/16 cell. Opposite sides
    // use the same two axes so a partial neighbour never hides a larger face.
    private static final class Coverage {
        final int[][] row = new int[6][16];
        void include(float[] a, float[] b) {
            int[] lo = new int[3], hi = new int[3];
            for (int i = 0; i < 3; i++) {
                lo[i] = Math.round(Math.min(a[i], b[i]) * 16);
                hi[i] = Math.round(Math.max(a[i], b[i]) * 16);
            }
            for (int d = 0; d < 6; ++d) {
                int n = d < 2 ? 1 : d < 4 ? 2 : 0;
                if ((d & 1) == 0 ? lo[n] != 0 : hi[n] != 16) continue;
                int x = (n + 1) % 3, y = (n + 2) % 3;
                int mask = (1 << hi[x]) - (1 << lo[x]);
                for (int v = lo[y]; v < hi[y]; ++v) row[d][v] |= mask;
            }
        }
        boolean hides(int d, Coverage own) {
            boolean surface = false;
            for (int v = 0; v < 16; ++v) {
                int span = own == null ? 0xffff : own.row[d][v];
                if ((span & ~row[d ^ 1][v]) != 0) return false;
                surface |= span != 0;
            }
            return surface;
        }
    }

    private final Map<String, Coverage> coverage = new HashMap<>();

    private Coverage partial(String state) throws IOException {
        if (coverage.containsKey(state)) return coverage.get(state);
        String name = Voxel.base(state);
        Coverage c = null;
        // For these shapes the culling volume is the union of unrotated
        // model boxes. Keep the face for unsupported or non-solid volumes.
        if (name.endsWith("_slab") || name.endsWith("_stairs") || name.endsWith("_carpet")
                || name.equals("snow") || name.equals("farmland") || name.equals("dirt_path")) {
            c = new Coverage();
            for (Part part : parts(state, 0)) for (Element el : model(part.model()).elements()) {
                float[] a = el.from(), b = el.to();
                if (el.axis() != null || a[0] < 0 || a[1] < 0 || a[2] < 0 || b[0] > 16 || b[1] > 16 || b[2] > 16)
                    continue;
                c.include(rotateBlock(new float[]{a[0]/16, a[1]/16, a[2]/16}, part.x(), part.y()),
                        rotateBlock(new float[]{b[0]/16, b[1]/16, b[2]/16}, part.x(), part.y()));
            }
        }
        coverage.put(state, c);
        return c;
    }

    // The first corner's new face index is the number of quarter turns
    // that restore the world-space UV basis. Rotate the explicit UV rectangle
    // too, including cropped and mirrored textures on partial blocks.
    private static int uvTurns(int dir, Part part) {
        if (!part.uvlock() || (part.x() == 0 && part.y() == 0)) return 0;
        int[] c = CORNERS[dir][0];
        float[] point = rotateBlock(new float[]{c[0], c[1], c[2]}, part.x(), part.y());
        int face = rotateDir(dir, part.x(), part.y());
        for (int i = 0; i < 4; i++) {
            int[] to = CORNERS[face][i];
            if (point[0] == to[0] && point[1] == to[1] && point[2] == to[2]) return i;
        }
        throw new IllegalArgumentException("Non-orthogonal model rotation");
    }

    int tintOf(String name) {
        if (name.equals("birch_leaves")) return 0x80A755;
        if (name.equals("spruce_leaves")) return 0x619961;
        // the model has tint indices (block/leaves), but vanilla registers no colour for these: untinted
        if (name.equals("cherry_leaves") || name.equals("azalea_leaves") || name.equals("flowering_azalea_leaves")) return 0xFFFFFF;
        if (name.endsWith("_leaves") || name.equals("vine")) return foliage;
        if (name.equals("lily_pad")) return 0x208030;
        if (name.equals("water") || name.equals("bubble_column")) return water;
        if (name.contains("redstone_wire")) return 0xFF0000;
        if (name.equals("melon_stem") || name.equals("pumpkin_stem")) return 0xE0C71C;
        return grass;   // grass_block, short_grass, fern, tall grass, sugar cane, ...
    }

    private record Material(int solid, int cutout) {
        Material(String name) { this(BlockMaterial.vanilla(name, false), BlockMaterial.vanilla(name, true)); }
    }
    private final Map<String, Material> materials = new HashMap<>();

    private int classify(String sprite, boolean cutout) {
        Material material = materials.computeIfAbsent(sprite, Material::new);
        return cutout ? material.cutout() : material.solid();
    }

    // ------------------------------------------------------------------ baking
    /** quads per section key (sx, sy, sz) */
    final Map<Long, ByteArrayOutputStream> sections = new HashMap<>();
    int quadCount;

    private static long sectionKey(int sx, int sy, int sz) { return Voxel.key(sx, sy, sz); }

    /** rgb: r | g << 8 | b << 16; alphas: byte v = vertex v's alpha (0xffffffff: 255 everywhere) */
    private void emit(int bx, int by, int bz, float[][] pos, float[][] uv, int rgb, int alphas, int material) {
        // the section of the block; positions relative to its origin
        int sx = Math.floorDiv(bx, 16), sy = Math.floorDiv(by, 16), sz = Math.floorDiv(bz, 16);
        ByteBuffer b = ByteBuffer.allocate(QUAD).order(ByteOrder.nativeOrder());
        for (int v = 0; v < 4; ++v) {
            b.putFloat(bx - 16 * sx + pos[v][0]).putFloat(by - 16 * sy + pos[v][1]).putFloat(bz - 16 * sz + pos[v][2]);
            b.putFloat(uv[v][0]).putFloat(uv[v][1]);
            b.putInt((alphas >>> 8 * v & 255) << 24 | (rgb & 0xffffff));
        }
        b.putInt(material);
        sections.computeIfAbsent(sectionKey(sx, sy, sz), k -> new ByteArrayOutputStream()).writeBytes(b.array());
        ++quadCount;
    }

    float[] atlasUv(String sprite, float u, float v) {
        int[] s = sprites.get(sprite);
        return new float[]{(s[0] + u / 16f * s[2]) / atlasW, (s[1] + v / 16f * s[3]) / atlasRows};
    }

    private CapturedTints recorded;

    void bakeCommands(Voxel world) throws IOException {
        recorded = new CapturedTints(reference);
        try { bake(world); }
        finally { recorded = null; }
    }

    private int waterColor(int x, int y, int z) {
        return recorded == null ? water : recorded.sample(x, y, z, null, water);
    }

    void bake(Voxel world) throws IOException {
        sections.clear(); quadCount = 0;
        for (var e : world.blocks.entrySet()) {
            long k = e.getKey();
            int x = Voxel.kx(k), y = Voxel.ky(k), z = Voxel.kz(k);
            String state = e.getValue(), name = Voxel.base(state);
            if (name.equals("water")) { water(world, x, y, z); continue; }
            if (name.equals("lava")) { fluid(world, x, y, z, "lava", "lava_still", "lava_flow", 0xFFFFFF); continue; }
            state = connect(world, x, y, z, state);
            long seed = (x * 3129871L) ^ (z * 116129781L) ^ y;
            seed = seed * seed * 42317861L + seed * 11L;
            boolean waterlogged = wet(state);
            for (Part p : parts(state, seed)) bakePart(world, x, y, z, name, state, p);
            if (waterlogged) water(world, x, y, z);
        }
    }

    /** pane / bars / fence / wall connections from the neighbours when the state does not give them */
    private String connect(Voxel w, int x, int y, int z, String state) throws IOException {
        String name = Voxel.base(state);
        boolean pane = name.endsWith("_pane") || name.equals("iron_bars"), fence = name.endsWith("_fence"), wall = name.endsWith("_wall");
        if (!(pane || fence || wall) || state.contains("north=")) return state;
        Map<String, String> p = props(state);
        String[] sides = {"north", "south", "west", "east"};
        int[][] d = {{0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};
        for (int i = 0; i < 4; ++i) {
            String n = w.get(x + d[i][0], y, z + d[i][2]);
            String nb = n == null ? null : Voxel.base(n);
            boolean c = n != null && (opaque(n) || (pane && (nb.endsWith("_pane") || nb.equals("iron_bars") || nb.endsWith("glass")))
                    || (fence && nb.endsWith("_fence") && nb.contains("nether") == name.contains("nether")) || (fence && nb.endsWith("_fence_gate"))
                    || (wall && (nb.endsWith("_wall") || nb.endsWith("_fence_gate"))));
            p.put(sides[i], wall ? (c ? "low" : "none") : String.valueOf(c));
        }
        if (wall && !p.containsKey("up")) p.put("up", "true");
        StringBuilder b = new StringBuilder(name).append('[');
        for (var e : p.entrySet()) b.append(e.getKey()).append('=').append(e.getValue()).append(',');
        b.setLength(b.length() - 1);
        return b.append(']').toString();
    }

    private void bakePart(Voxel w, int x, int y, int z, String name, String state, Part part) throws IOException {
        Model m = model(part.model());
        boolean cutout = false;
        for (Element el : m.elements()) for (Face f : el.faces().values()) { String s = resolve(m, f.texture()); if (s != null && Boolean.TRUE.equals(spriteAlpha.get(s))) cutout = true; }
        boolean nonSolid = cutout || translucent(name);
        for (Element el : m.elements()) {
            for (var fe : el.faces().entrySet()) {
                int dir = dirIndex(fe.getKey());
                Face face = fe.getValue();
                String sprite = resolve(m, face.texture());
                if (sprite == null || !sprites.containsKey(sprite)) { if (sprite != null && warned.add(sprite)) System.out.println("Baker: no sprite " + sprite + " (" + name + ")"); continue; }
                // culling against the neighbour on the cull side (rotated with the variant)
                if (face.cull() != null) {
                    int cd = rotateDir(dirIndex(face.cull()), part.x(), part.y());
                    String n = w.get(x + NORMAL[cd][0], y + NORMAL[cd][1], z + NORMAL[cd][2]);
                    if (n != null) {
                        String nb = Voxel.base(n);
                        if (opaque(n)) continue;
                        Coverage neighbour = partial(n);
                        if (neighbour != null && neighbour.hides(cd, partial(state))) continue;
                        if (nb.equals(name) && (TRANSLUCENT_SAME.contains(name) || name.endsWith("stained_glass"))) continue;
                    }
                }
                float[][] pos = new float[4][];
                for (int v = 0; v < 4; ++v) {
                    int[] c = CORNERS[dir][v];
                    float[] p = {(c[0] == 0 ? el.from()[0] : el.to()[0]) / 16f, (c[1] == 0 ? el.from()[1] : el.to()[1]) / 16f, (c[2] == 0 ? el.from()[2] : el.to()[2]) / 16f};
                    if (el.axis() != null && el.angle() != 0) p = rotateElement(p, el);
                    pos[v] = rotateBlock(p, part.x(), part.y());
                }
                float[] r = face.uv() != null ? face.uv() : defaultUv(dir, el.from(), el.to());
                int rot = face.rotation();
                int turns = uvTurns(dir, part);
                // vanilla BakedQuadFactory: the face's UVs move towards their centre by the sprite's frame delta
                // (4 / the atlas size in pixels), against bleeding across the sprite border
                float shrink = 4f / Math.max(atlasW, atlasRows), cu0 = (r[0] + r[2]) / 2, cv0 = (r[1] + r[3]) / 2;
                r = new float[]{r[0] + (cu0 - r[0]) * shrink, r[1] + (cv0 - r[1]) * shrink, r[2] + (cu0 - r[2]) * shrink, r[3] + (cv0 - r[3]) * shrink};
                float[][] corner = {{r[0], r[1]}, {r[0], r[3]}, {r[2], r[3]}, {r[2], r[1]}};
                float[][] uv = new float[4][];
                for (int v = 0; v < 4; ++v) {
                    float[] cu = corner[(v + rot / 90) % 4];
                    float u = cu[0], t = cu[1];
                    for (int i = 0; i < turns; ++i) {
                        float old = u; u = t; t = 16 - old;
                    }
                    uv[v] = atlasUv(sprite, u, t);
                }
                int tint = face.tint() >= 0 ? tintOf(name) : 0xFFFFFF;
                if (face.tint() >= 0 && recorded != null)
                    tint = recorded.sample(x, y, z, sprites.get(sprite), tint);
                int colourTint = (tint >> 16 & 255) | (tint & 0xff00) | (tint & 255) << 16;   // r | g << 8 | b << 16
                int material = classify(sprite, nonSolid);
                int kind = material & 255;
                int alphas = kind == 5 ? emitterMedium(w, x, y, z, pos) : 0xffffffff;
                emit(x, y, z, pos, uv, colourTint, alphas, material);
            }
        }
    }

    private static float[] rotateElement(float[] p, Element el) {
        double a = Math.toRadians(el.angle()), c = Math.cos(a), s = Math.sin(a);
        double ox = el.origin()[0] / 16, oy = el.origin()[1] / 16, oz = el.origin()[2] / 16;
        double x = p[0] - ox, y = p[1] - oy, z = p[2] - oz, sc = el.rescale() ? 1 / Math.cos(a) : 1;
        double nx = x, ny = y, nz = z;
        switch (el.axis()) {
            case "y" -> { nx = x * c + z * s; nz = -x * s + z * c; nx *= sc; nz *= sc; }
            case "x" -> { ny = y * c - z * s; nz = y * s + z * c; ny *= sc; nz *= sc; }
            default -> { nx = x * c - y * s; ny = x * s + y * c; nx *= sc; ny *= sc; }
        }
        return new float[]{(float)(nx + ox), (float)(ny + oy), (float)(nz + oz)};
    }

    /** EmitterMedia: vertex alpha bytes = 0 (air) or the water's material word when the face emits into water */
    private int emitterMedium(Voxel w, int x, int y, int z, float[][] pos) {
        double ax = pos[1][0] - pos[0][0], ay = pos[1][1] - pos[0][1], az = pos[1][2] - pos[0][2];
        double bx = pos[2][0] - pos[0][0], by = pos[2][1] - pos[0][1], bz = pos[2][2] - pos[0][2];
        double nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx, l = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (l < 1e-9) return 0;
        double cx = x + .25 * (pos[0][0] + pos[1][0] + pos[2][0] + pos[3][0]) + .05 * nx / l;
        double cy = y + .25 * (pos[0][1] + pos[1][1] + pos[2][1] + pos[3][1]) + .05 * ny / l;
        double cz = z + .25 * (pos[0][2] + pos[1][2] + pos[2][2] + pos[3][2]) + .05 * nz / l;
        int px = (int)Math.floor(cx), py = (int)Math.floor(cy), pz = (int)Math.floor(cz);
        String s = w.get(px, py, pz);
        boolean wet = s != null && (Voxel.base(s).equals("water") || wet(s));
        if (!wet) return 0;
        double h = isWater(w, px, py + 1, pz) ? 1 : 8 / 9.0;
        if (cy >= py + h) return 0;
        int word = 3 | (waterColor(px, py, pz) & 0xFFFFFF) << 8;
        return word;   // byte v of the word goes to vertex v's alpha
    }

    /** blocks that stand in water: waterlogged ones and the plants that only exist in water */
    static final Set<String> WATERY = Set.of("seagrass", "tall_seagrass", "kelp", "kelp_plant", "bubble_column");
    static boolean wet(String state) { return state.contains("waterlogged=true") || WATERY.contains(Voxel.base(state)); }
    private boolean isWater(Voxel w, int x, int y, int z) {
        String s = w.get(x, y, z);
        return s != null && (Voxel.base(s).equals("water") || wet(s));
    }

    private void water(Voxel w, int x, int y, int z) throws IOException { fluid(w, x, y, z, "water", "water_still", "water_flow", waterColor(x, y, z)); }

    /** FluidRenderer for a source block: top at 8/9 (1 under more fluid), faces inset by .001, still sprite on top */
    private void fluid(Voxel w, int x, int y, int z, String kindName, String still, String flow, int tint) throws IOException {
        boolean waterKind = kindName.equals("water");
        java.util.function.IntPredicate same = d -> {
            int nx = x + NORMAL[d][0], ny = y + NORMAL[d][1], nz = z + NORMAL[d][2];
            String s = w.get(nx, ny, nz);
            if (s == null) return false;
            return waterKind ? isWater(w, nx, ny, nz) : Voxel.base(s).equals(kindName);
        };
        float h = same.test(1) ? 1f : 8f / 9f;
        int colourTint = (tint >> 16 & 255) | (tint & 0xff00) | (tint & 255) << 16;
        int material = classify(still, false);
        if (waterKind) material = 3 | ((tint >> 16 & 255) << 16 | (tint & 0xff00) | (tint & 255)) << 8;
        int alphas = waterKind ? 0xffffffff : 0;
        for (int d = 0; d < 6; ++d) {
            if (same.test(d)) continue;
            String n = w.get(x + NORMAL[d][0], y + NORMAL[d][1], z + NORMAL[d][2]);
            if (d != 1 && n != null && opaque(n)) continue;
            if (d == 1 && h >= 1f) continue;
            float e = .001f;
            float[][] pos = new float[4][];
            for (int v = 0; v < 4; ++v) {
                int[] c = CORNERS[d][v];
                float px = c[0], py = c[1] == 0 ? 0 : h, pz = c[2];
                if (d == 0) py = e; else if (d == 1) py = h - e;
                if (d == 2) pz = e; else if (d == 3) pz = 1 - e; else if (d == 4) px = e; else if (d == 5) px = 1 - e;
                pos[v] = new float[]{px, py, pz};
            }
            String sprite = d <= 1 ? still : flow;
            if (!sprites.containsKey(sprite)) sprite = still;
            float[][] corner = {{0, 0}, {0, 16}, {16, 16}, {16, 0}};
            if (d > 1) corner = new float[][]{{0, (1 - h) * 8}, {0, 8}, {8, 8}, {8, (1 - h) * 8}};
            float[][] uv = new float[4][];
            for (int v = 0; v < 4; ++v) uv[v] = atlasUv(sprite, corner[v][0], corner[v][1]);
            emit(x, y, z, pos, uv, colourTint, alphas, material);
        }
    }

    // ------------------------------------------------------------------ scene
    /** the sections with Contacts marks (shared transmissive faces), as SceneSnapshot.Section records */
    List<SceneSnapshot.Section> sectionRecords() {
        Map<Long, ByteBuffer> bufs = new HashMap<>();
        Map<Long, Contacts.Index> idx = new HashMap<>();
        for (var e : sections.entrySet()) {
            ByteBuffer b = ByteBuffer.allocateDirect(e.getValue().size()).order(ByteOrder.nativeOrder());
            b.put(e.getValue().toByteArray()).flip();
            bufs.put(e.getKey(), b);
            var index = new Contacts.Index();
            Contacts.add(index, b.duplicate().order(ByteOrder.nativeOrder()), b.remaining() / QUAD, 0);
            idx.put(e.getKey(), index);
        }
        List<SceneSnapshot.Section> out = new ArrayList<>();
        int[][] sides = {{-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}};
        for (var e : bufs.entrySet()) {
            long k = e.getKey();
            int sx = Voxel.kx(k), sy = Voxel.ky(k), sz = Voxel.kz(k);
            var around = new Contacts.Index[6];
            for (int i = 0; i < sides.length; ++i) {
                int[] side = sides[i];
                around[i] = idx.get(sectionKey(sx + side[0], sy + side[1], sz + side[2]));
            }
            ByteBuffer b = e.getValue();
            Contacts.mark(b, idx.get(k), around);
            out.add(new SceneSnapshot.Section(sx, sy, sz, b.remaining() / QUAD, b));
        }
        return out;
    }

    /** An absolute-coordinate showcase scene. Only the atlas is shared with the reference. */
    SceneSnapshot snapshot(float[] camera, float exposure, int width, int height) {
        var s = new SceneSnapshot();
        s.camera = camera.clone();
        s.exposure = exposure;
        s.width = width;
        s.height = height;
        s.atlasW = reference.atlasW;
        s.atlasH = reference.atlasH;
        s.atlasUvRows = reference.atlasUvRows;
        s.pbrW = reference.pbrW;
        s.pbrH = reference.pbrH;
        s.atlas = reference.atlas;
        s.spec = reference.spec;
        s.normal = reference.normal;
        s.sections.addAll(sectionRecords());
        return s;
    }

    /** Replay a build script at its recorded pose, including the floating origin and weather. */
    SceneSnapshot replay() {
        var s = snapshot(reference.camera, reference.exposure, reference.width, reference.height);
        s.originX = reference.originX;
        s.originZ = reference.originZ;
        s.cameraMedium = reference.cameraMedium;
        s.hdri = reference.hdri;
        s.hdriW = reference.hdriW;
        s.hdriH = reference.hdriH;
        s.fitLandscape();
        return s;
    }
}
