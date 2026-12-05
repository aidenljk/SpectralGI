package dev.spectralgi;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteContents;
import net.minecraft.client.texture.SpriteLoader;
import net.minecraft.resource.Resource;
import net.minecraft.resource.ResourceManager;
import net.minecraft.util.Identifier;
import org.lwjgl.system.MemoryUtil;

/**
 * LabPBR _s/_n atlases in the block atlas layout; pixels are RGBA bytes, row 0 = top. Resource-pack maps are used
 * where present; every other sprite gets generated maps from the material database below (generate()):
 * per-texel smoothness / F0 / porosity-SSS from the material class modulated by the texture's own relief, and
 * tangent-space normals from a height field derived from the albedo (Sobel, wrapping within the sprite).
 */
final class PbrAtlas {
    static volatile int packSprites, generatedSprites;
    private record Region(String name, int x, int y, int w, int h, boolean hasS, boolean hasN) {}
    private final List<Region> regions = new ArrayList<>();
    private static final int NORMAL = rgba(128, 128, 255, 255);
    private static final Set<String> IRON = Set.of("iron_bars", "chain", "anvil", "anvil_top", "chipped_anvil",
            "chipped_anvil_top", "damaged_anvil", "damaged_anvil_top", "rail", "rail_corner", "powered_rail",
            "powered_rail_on", "detector_rail", "detector_rail_on", "activator_rail", "activator_rail_on",
            "iron_trapdoor", "heavy_weighted_pressure_plate");
    private static final Set<String> PLANTS = Set.of("grass_block_top", "grass_block_side_overlay", "short_grass",
            "tall_grass_top", "tall_grass_bottom", "fern", "vine", "sugar_cane", "lily_pad", "dandelion", "poppy",
            "blue_orchid", "allium", "azure_bluet", "oxeye_daisy", "cornflower", "lily_of_the_valley");
    private static final Set<String> ROUGH = Set.of("sand", "red_sand", "dirt", "coarse_dirt", "gravel", "snow", "mud", "clay");
    private final int width, height;
    private ByteBuffer spec, normal;

    PbrAtlas(SpriteLoader.StitchResult layout) {
        width = layout.width();
        height = layout.height();
        int pixels = Math.multiplyExact(width, height);
        spec = MemoryUtil.memAlloc(Math.multiplyExact(pixels, 4)).order(ByteOrder.LITTLE_ENDIAN);
        normal = MemoryUtil.memAlloc(pixels * 4).order(ByteOrder.LITTLE_ENDIAN);
        IntBuffer s = spec.asIntBuffer(), n = normal.asIntBuffer();
        int fallback = defaultSpec("");
        for (int i = 0; i < pixels; ++i) { s.put(i, fallback); n.put(i, NORMAL); }
        ResourceManager resources = MinecraftClient.getInstance().getResourceManager();
        int found = 0, failures = 0;
        Exception first = null;
        for (var entry : layout.regions().entrySet()) {
            Identifier id = entry.getKey();
            Sprite sprite = entry.getValue();
            int x = sprite.getX(), y = sprite.getY();
            int w = Math.min(width - x, sprite.getContents().getWidth()), h = Math.min(height - y, sprite.getContents().getHeight());
            if (x < 0 || y < 0 || w <= 0 || h <= 0) continue;
            String path = id.getPath();
            int spriteSpec = defaultSpec(path.substring(path.lastIndexOf('/') + 1));
            fill(s, x, y, w, h, spriteSpec);
            boolean hasS = false, hasN = false;
            try {
                hasS = copy(resources, id, "_s", s, x, y, w, h, sprite.getContents());
                hasN = copy(resources, id, "_n", n, x, y, w, h, sprite.getContents());
                if (hasS || hasN) ++found;
            } catch (Exception | LinkageError e) {
                fill(s, x, y, w, h, spriteSpec);
                fill(n, x, y, w, h, NORMAL);
                hasS = hasN = false;
                if (failures++ == 0) first = e instanceof Exception ex ? ex : new RuntimeException(e);
            }
            regions.add(new Region(path.substring(path.lastIndexOf('/') + 1), x, y, w, h, hasS, hasN));
        }
        packSprites = found;
        if (failures > 0) SpectralClient.LOG.warn("PBR atlas: {} sprites had unreadable _s/_n textures; using defaults", failures, first);
    }

    /** Copies the top frame of {@code <ns>:textures/<path><suffix>.png}, nearest-neighbour resampled. */
    private boolean copy(ResourceManager resources, Identifier id, String suffix, IntBuffer dst,
                         int x, int y, int w, int h, SpriteContents contents) throws IOException {
        Optional<Resource> resource = resources.getResource(Identifier.of(id.getNamespace(), "textures/" + id.getPath() + suffix + ".png"));
        if (resource.isEmpty()) return false;
        try (InputStream in = resource.get().getInputStream(); NativeImage image = NativeImage.read(in)) {
            int iw = image.getWidth(), ih = image.getHeight();
            int spriteW = contents.getWidth(), spriteH = contents.getHeight();
            int frameH = Math.clamp(Math.round((float)iw * spriteH / spriteW), 1, ih);
            int[] row = new int[w];
            for (int py = 0; py < h; ++py) {
                int sy = Math.min(frameH - 1, py * frameH / spriteH);
                for (int px = 0; px < w; ++px) row[px] = image.getColor(Math.min(iw - 1, px * iw / spriteW), sy);
                dst.put((y + py) * width + x, row);
            }
        }
        return true;
    }

    private void fill(IntBuffer dst, int x, int y, int w, int h, int value) {
        for (int py = y; py < y + h; ++py)
            for (int i = py * width + x, end = i + w; i < end; ++i) dst.put(i, value);
    }

    /** Little-endian int whose memory bytes are R,G,B,A (same as NativeImage ABGR colours). */
    private static int rgba(int r, int g, int b, int a) { return a << 24 | b << 16 | g << 8 | r; }

    private static int spec(int smooth, int f0, int porosity) { return rgba(smooth, f0, porosity, 255); }

    static int defaultSpec(String name) {
        switch (name) {
            // vanilla metals: their texture IS the metal colour, so LabPBR's "albedo as F0" (255); the predefined metals
            case "gold_block": return spec(200, 255, 0);
            case "netherite_block": return spec(170, 255, 0);
            case "light_weighted_pressure_plate": return spec(170, 255, 0);
        }
        if (name.contains("copper") && !name.contains("copper_ore") && !name.startsWith("raw_copper")) {
            if (name.startsWith("exposed_")) return spec(150, 255, 0);
            if (name.startsWith("weathered_")) return spec(90, 30, 0);
            if (name.startsWith("oxidized_")) return spec(70, 20, 0);
            return spec(180, 255, 0);
        }
        if (IRON.contains(name) || name.startsWith("cauldron") || name.startsWith("hopper")
                || name.startsWith("iron_door") || name.startsWith("lightning_rod")) return spec(150, 255, 0);
        if (name.startsWith("polished_") || name.startsWith("smooth_") || name.endsWith("_concrete")
                || name.contains("quartz") && !name.contains("nether_quartz_ore")) return spec(150, 10, 0);
        if (name.endsWith("_glazed_terracotta")) return spec(220, 10, 0);
        if (name.equals("obsidian") || name.equals("crying_obsidian")) return spec(210, 12, 0);
        if (name.equals("deepslate_tiles") || name.equals("deepslate_bricks")) return spec(120, 10, 0);
        if (name.equals("packed_ice")) return spec(200, 5, 0);
        if (name.equals("blue_ice")) return spec(225, 5, 0);
        if (name.equals("amethyst_block") || name.equals("budding_amethyst") || name.equals("amethyst_cluster")
                || name.endsWith("_amethyst_bud")) return spec(170, 12, 120);
        if (name.startsWith("prismarine") || name.startsWith("dark_prismarine")) return spec(130, 10, 0);
        if (name.endsWith("_planks") || name.endsWith("_log") || name.endsWith("_log_top") || name.endsWith("_wood")
                || name.endsWith("_stem") || name.endsWith("_stem_top") || name.startsWith("stripped_")) return spec(60, 10, 0);
        if (name.endsWith("_leaves")) return spec(50, 10, 255);   // translucency .5: transmits what it reflects
        if (PLANTS.contains(name) || name.startsWith("large_fern_") || name.startsWith("kelp") || name.startsWith("seagrass")
                || name.startsWith("tall_seagrass") || name.startsWith("wheat_stage") || name.startsWith("carrots_stage")
                || name.startsWith("potatoes_stage") || name.startsWith("beetroots_stage") || name.endsWith("_tulip")
                || name.startsWith("sunflower_") || name.startsWith("lilac_") || name.startsWith("rose_bush_")
                || name.startsWith("peony_")) return spec(40, 10, 180);
        if (ROUGH.contains(name) || name.endsWith("_wool") || name.endsWith("terracotta")) return spec(15, 8, 40);
        return spec(40, 10, 0);
    }


    // ------------------------------------------------------------------ generated maps (material database)
    /** Material class of a sprite: base LabPBR spec, relief strength and how the relief modulates smoothness. */
    private record Profile(int spec, float relief, float smoothVariation, int oreF0, int oreSmooth) {}

    private static Profile profile(String name) {
        int base = defaultSpec(name);
        int smooth = base & 255, f0 = base >> 8 & 255;
        boolean metal = f0 >= 230;
        if (name.startsWith("water") || name.contains("glass") || name.equals("ice") || name.startsWith("frosted_ice")
                || name.startsWith("lava") || name.startsWith("fire") || name.startsWith("soul_fire") || name.equals("barrier"))
            return new Profile(base, 0f, 0f, 0, 0);
        if (metal) return new Profile(base, .3f, .35f, 0, 0);
        if (name.endsWith("_ore") || name.startsWith("deepslate_") && name.endsWith("_ore") || name.equals("ancient_debris_side")
                || name.equals("nether_gold_ore") || name.equals("nether_quartz_ore") || name.equals("gilded_blackstone")) {
            int oreF0 = name.contains("gold") ? 255 : name.contains("diamond") ? 44 : name.contains("emerald") ? 15
                      : name.contains("quartz") ? 12 : name.contains("lapis") ? 12 : name.contains("redstone") ? 11 : 0;
            int oreSmooth = name.contains("gold") ? 175 : name.contains("diamond") || name.contains("emerald") ? 215
                          : name.contains("lapis") || name.contains("quartz") ? 150 : 90;
            return new Profile(base, 1f, .5f, oreF0, oreSmooth);
        }
        if (name.contains("sandstone")) return new Profile(base, name.startsWith("smooth_") || name.startsWith("cut_") ? .25f : .5f, .3f, 0, 0);
        if (name.contains("cobble") || name.contains("brick") || name.contains("stone") || name.contains("deepslate")
                || name.contains("andesite") || name.contains("diorite") || name.contains("granite") || name.contains("tuff")
                || name.contains("basalt") || name.contains("netherrack") || name.contains("end_stone") || name.contains("calcite")
                || name.contains("dripstone") || name.contains("mossy")) {
            if (name.startsWith("polished_") || name.startsWith("smooth_")) return new Profile(base, .3f, .35f, 0, 0);
            return new Profile(base, 1f, .6f, 0, 0);
        }
        if (name.endsWith("_planks") || name.endsWith("_log") || name.endsWith("_log_top") || name.endsWith("_wood")
                || name.startsWith("stripped_") || name.endsWith("_stem") || name.contains("door") || name.contains("trapdoor"))
            return new Profile(base, .6f, .5f, 0, 0);
        if (name.endsWith("_leaves") || (base >> 16 & 255) >= 65) return new Profile(base, .3f, .2f, 0, 0);
        if (name.endsWith("_wool") || name.endsWith("_carpet")) return new Profile(base, .5f, .2f, 0, 0);
        if (name.endsWith("_concrete") || name.endsWith("_glazed_terracotta") || name.contains("quartz") || smooth >= 150)
            return new Profile(base, .2f, .25f, 0, 0);
        if (name.equals("sand") || name.equals("red_sand") || name.equals("gravel") || name.contains("dirt") || name.equals("mud")
                || name.equals("clay") || name.contains("soul_s") || name.endsWith("concrete_powder") || name.equals("snow"))
            return new Profile(base, .7f, .3f, 0, 0);
        return new Profile(base, .6f, .4f, 0, 0);
    }

    private static float lum(int abgr) {
        return (.2126f * (abgr & 255) + .7152f * (abgr >> 8 & 255) + .0722f * (abgr >> 16 & 255)) / 255f;
    }
    private static float sat(int abgr) {
        int r = abgr & 255, g = abgr >> 8 & 255, b = abgr >> 16 & 255;
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mx == 0 ? 0f : (mx - mn) / (float)mx;
    }

    /**
     * Fills spec and normal texels of every sprite the resource packs left empty, from the block atlas colours
     * (RGBA bytes, row 0 = top, the layout of this atlas).
     */
    synchronized void generate(ByteBuffer albedo) {
        if (spec == null || albedo == null || albedo.capacity() < width * height * 4) return;
        IntBuffer s = spec.asIntBuffer(), n = normal.asIntBuffer(), a = albedo.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        int count = 0;
        for (Region r : regions) {
            if (r.hasS && r.hasN) continue;
            Profile pr = profile(r.name);
            int w = r.w, h = r.h, pixels = w * h;
            float[] height = new float[pixels];
            boolean[] solid = new boolean[pixels];
            double mean = 0, satMean = 0; int opaque = 0;
            for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                int c = a.get((r.y + y) * width + r.x + x);
                int i = y * w + x;
                solid[i] = (c >>> 24) >= 96;
                height[i] = lum(c);
                if (solid[i]) { mean += height[i]; satMean += sat(c); ++opaque; }
            }
            if (opaque == 0) continue;
            mean /= opaque; satMean /= opaque;
            double var = 0;
            for (int i = 0; i < pixels; ++i) if (solid[i]) var += (height[i] - mean) * (height[i] - mean);
            float sd = (float)Math.max(.04, Math.sqrt(var / opaque));
            // Normalised relief in [0,1] around the sprite mean (transparent texels take the mean).
            float[] rel = new float[pixels];
            for (int i = 0; i < pixels; ++i) rel[i] = solid[i] ? Math.clamp(.5f + (height[i] - (float)mean) / (4f * sd), 0f, 1f) : .5f;
            int smooth0 = pr.spec & 255, f00 = pr.spec >> 8 & 255, por0 = pr.spec >> 16 & 255;
            float k = pr.relief * Math.max(w, 16) / 16f;          // relief per texel, independent of the texture size
            for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                int i = y * w + x, at = (r.y + y) * width + r.x + x;
                if (!r.hasN) {
                    if (!solid[i] || pr.relief <= 0f) n.put(at, NORMAL);
                    else {
                        // Sobel with wrap-around (sprites tile); +x along u, +y along v (image down, DirectX convention)
                        float gx = 0, gy = 0;
                        for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx) {
                            float v = rel[Math.floorMod(y + dy, h) * w + Math.floorMod(x + dx, w)];
                            float wx = dx * (dy == 0 ? 2 : 1), wy = dy * (dx == 0 ? 2 : 1);
                            gx += wx * v; gy += wy * v;
                        }
                        float nx = -k * gx * .25f, ny = -k * gy * .25f, nz = 1f;
                        float len = (float)Math.sqrt(nx * nx + ny * ny + nz * nz);
                        nx /= len; ny /= len;
                        n.put(at, rgba(Math.round((nx * .5f + .5f) * 255), Math.round((ny * .5f + .5f) * 255), 255,
                                       Math.round(rel[i] * 255)));
                    }
                }
                if (!r.hasS) {
                    int c = a.get(at);
                    int smooth = smooth0, f0 = f00, por = por0;
                    if (solid[i]) {
                        // crevices (low relief) are rougher; raised, brighter texels smoother
                        smooth = Math.clamp(Math.round(smooth0 * (1f + pr.smoothVariation * (rel[i] - .5f) * 2f)), 0, 255);
                        if (pr.oreF0 > 0 && sat(c) > satMean + .18f) { f0 = pr.oreF0; smooth = pr.oreSmooth; }
                        if (por < 65 && por > 0) por = Math.clamp(Math.round(por * (1.5f - rel[i])), 0, 64);
                    }
                    s.put(at, spec(smooth, f0, por));
                }
            }
            ++count;
        }
        generatedSprites = count;
    }

    ByteBuffer spec() { return spec; }
    ByteBuffer normal() { return normal; }
    int width() { return width; }
    int height() { return height; }

    synchronized void free() {
        if (spec != null) MemoryUtil.memFree(spec);
        if (normal != null) MemoryUtil.memFree(normal);
        spec = normal = null;
    }
}
