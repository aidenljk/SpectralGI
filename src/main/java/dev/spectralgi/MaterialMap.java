package dev.spectralgi;

import dev.spectralgi.api.MaterialTexture;
import java.nio.IntBuffer;
import java.util.Set;

/** Material classification and relief synthesis shared by the game and the headless sprite baker. */
final class MaterialMap {
    private MaterialMap() {}

    static final int NORMAL = rgba(128, 128, 255, 255);
    private static final Set<String> IRON = Set.of("iron_block", "iron_bars", "chain", "anvil", "anvil_top", "chipped_anvil",
            "chipped_anvil_top", "damaged_anvil", "damaged_anvil_top", "rail", "rail_corner", "powered_rail",
            "powered_rail_on", "detector_rail", "detector_rail_on", "activator_rail", "activator_rail_on",
            "iron_trapdoor", "heavy_weighted_pressure_plate");
    private static final Set<String> PLANTS = Set.of("short_grass",
            "tall_grass_top", "tall_grass_bottom", "fern", "vine", "sugar_cane", "lily_pad", "dandelion", "poppy",
            "blue_orchid", "allium", "azure_bluet", "oxeye_daisy", "cornflower", "lily_of_the_valley");
    private static final Set<String> ROUGH = Set.of("sand", "red_sand", "dirt", "coarse_dirt", "gravel", "snow", "mud", "clay");

    /** Little-endian int whose memory bytes are R,G,B,A (same as NativeImage ABGR colours). */
    private static int rgba(int r, int g, int b, int a) { return a << 24 | b << 16 | g << 8 | r; }

    private static int spec(int smooth, int f0, int porosity) { return rgba(smooth, f0, porosity, 255); }

    // Internal tags for generated maps. Unknown metal IDs in packs retain their albedo-F0 behaviour.
    static final int IRON_TAG = 238, GOLD_TAG = 239, COPPER_TAG = 242;
    static int canonicalSpec(int texel) {
        int metal = texel >>> 8 & 255;
        return metal >= 238 && metal < 255 ? texel | 0xff00 : texel;
    }

    // Spatial scattering is reserved for opaque blocks. Air/glass interfaces,
    // masked sprites and foliage keep their separate transport models.
    static int diffusionProfile(String name) {
        return switch (name) {
            case "snow" -> 1;
            case "powder_snow" -> 2;
            case "packed_ice" -> 3;
            case "blue_ice" -> 4;
            case "honeycomb_block" -> 5;
            case "calcite", "quartz_block_side", "quartz_block_top", "quartz_block_bottom" -> 6;
            default -> 0;
        };
    }

    /** The SSS range starts at 65 (zero weight). Metal texels cannot scatter inside a dielectric. */
    static boolean hasDiffusion(IntBuffer spec, int x, int y, int w, int h, int stride) {
        for (int row = 0; row < h; ++row)
            for (int i = (y + row) * stride + x, end = i + w; i < end; ++i) {
                int t = spec.get(i);
                if ((t >>> 8 & 255) < 230 && (t >>> 16 & 255) > 65) return true;
            }
        return false;
    }

    /** LabPBR _s alpha is linear emission. Zero and implicit opaque alpha do not emit. */
    static boolean emits(IntBuffer spec, int x, int y, int w, int h, int stride) {
        for (int row = 0; row < h; ++row)
            for (int i = (y + row) * stride + x, end = i + w; i < end; ++i) {
                int a = spec.get(i) >>> 24;
                if (a > 0 && a < 255) return true;
            }
        return false;
    }

    private static int bareMetal(int smooth, int id) { return spec(smooth, id, 254); }

    static int finish(String name, boolean authored) {
        if (authored) return 0;
        if (name.endsWith("_wool") || name.endsWith("_carpet") && !name.endsWith("moss_carpet"))
            return MaterialTexture.withSheen(0, .88f);
        if (name.endsWith("_planks")) return MaterialTexture.withGrain(0, MaterialTexture.GrainAxis.U, .20f);
        if (name.startsWith("stripped_") && (name.endsWith("_log") || name.endsWith("_stem")))
            return MaterialTexture.withGrain(0, MaterialTexture.GrainAxis.V, .26f);
        return 0;
    }

    static int defaultSpec(String name) {
        if (name.startsWith("waxed_")) name = name.substring(6);
        switch (name) {
            // Preserve the brightness pattern without applying the metal colour twice.
            case "gold_block": return bareMetal(200, GOLD_TAG);
            case "netherite_block": return spec(170, 255, 0);
            case "light_weighted_pressure_plate": return bareMetal(170, GOLD_TAG);
        }
        if (name.contains("copper") && !name.contains("copper_ore") && !name.startsWith("raw_copper")) {
            if (name.startsWith("exposed_")) return bareMetal(140, COPPER_TAG);
            if (name.startsWith("weathered_")) return spec(90, 30, 0);
            if (name.startsWith("oxidized_")) return spec(70, 20, 0);
            return bareMetal(180, COPPER_TAG);
        }
        if (IRON.contains(name) || name.startsWith("cauldron") || name.startsWith("hopper")
                || name.startsWith("iron_door")) return bareMetal(150, IRON_TAG);
        if (name.startsWith("lightning_rod")) return bareMetal(170, COPPER_TAG);
        if (name.startsWith("polished_") || name.startsWith("smooth_") || name.endsWith("_concrete")
                || name.contains("quartz") && !name.contains("nether_quartz_ore")) return spec(150, 10, 0);
        if (name.endsWith("_glazed_terracotta")) return spec(220, 10, 0);
        if (name.equals("obsidian") || name.equals("crying_obsidian")) return spec(210, 12, 0);
        if (name.equals("deepslate_tiles") || name.equals("deepslate_bricks")) return spec(120, 10, 0);
        // R encodes 1 - sqrt(GGX alpha). Keep clear windows polished.
        if (name.contains("glass")) return spec(255, 10, 0);
        if (name.equals("ice")) return spec(226, 5, 0);
        if (name.startsWith("frosted_ice")) return spec(142, 5, 0);
        if (name.equals("packed_ice")) return spec(200, 5, 0);
        if (name.equals("blue_ice")) return spec(225, 5, 0);
        if (name.equals("amethyst_block") || name.equals("budding_amethyst") || name.equals("amethyst_cluster")
                || name.endsWith("_amethyst_bud")) return spec(170, 12, 120);
        if (name.startsWith("prismarine") || name.startsWith("dark_prismarine")) return spec(130, 10, 0);
        if (name.endsWith("_planks") || name.endsWith("_log") || name.endsWith("_log_top") || name.endsWith("_wood")
                || name.endsWith("_stem") || name.endsWith("_stem_top") || name.startsWith("stripped_")) return spec(60, 10, 32);
        if (name.equals("snow") || name.equals("powder_snow")) return spec(76, 5, 36);
        if (name.endsWith("_leaves")) return spec(50, 10, 255);   // translucency .5: transmits what it reflects
        // Grass on a dirt block has opaque backing. A transmission
        // channel here sends light into the ground and suppresses both
        // porous wetting and the exposed snow layer on whole hillsides.
        if (name.equals("grass_block_top") || name.equals("grass_block_side_overlay")) return spec(40, 10, 46);
        if (PLANTS.contains(name) || name.startsWith("large_fern_") || name.startsWith("kelp") || name.startsWith("seagrass")
                || name.startsWith("tall_seagrass") || name.startsWith("wheat_stage") || name.startsWith("carrots_stage")
                || name.startsWith("potatoes_stage") || name.startsWith("beetroots_stage") || name.endsWith("_tulip")
                || name.startsWith("sunflower_") || name.startsWith("lilac_") || name.startsWith("rose_bush_")
                || name.startsWith("peony_")) return spec(40, 10, 180);
        if (MaterialTexture.sheen(finish(name, false)) > 0) return spec(20, 9, 54);
        if (ROUGH.contains(name) || name.endsWith("terracotta")) return spec(15, 8, 40);
        return spec(40, 10, 18);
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
        if (metal) return new Profile(base, .18f, .13f, 0, 0);
        if (name.endsWith("_ore") || name.equals("ancient_debris_side") || name.equals("gilded_blackstone")) {
            int oreF0 = name.contains("gold") || name.startsWith("gilded_") ? GOLD_TAG
                      : name.contains("copper") ? COPPER_TAG : name.contains("iron") ? IRON_TAG
                      : name.contains("diamond") ? 44 : name.contains("emerald") ? 15
                      : name.contains("quartz") ? 12 : name.contains("lapis") ? 12 : name.contains("redstone") ? 11 : 0;
            int oreSmooth = oreF0 >= 230 ? 175 : name.contains("diamond") || name.contains("emerald") ? 215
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

    /** Writes only missing channels. The input and output regions share the atlas stride. */
    static boolean generate(String name, int x0, int y0, int w, int h, int width, boolean hasS, boolean hasN,
                            IntBuffer a, IntBuffer s, IntBuffer n) {
        if (hasS && hasN) return false;
        Profile pr = profile(name);
        int pixels = w * h;
        float[] height = new float[pixels];
        boolean[] solid = new boolean[pixels];
        double mean = 0, satMean = 0; int opaque = 0;
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            int c = a.get((y0 + y) * width + x0 + x);
            int i = y * w + x;
            solid[i] = (c >>> 24) >= 96;
            height[i] = lum(c);
            if (solid[i]) { mean += height[i]; satMean += sat(c); ++opaque; }
        }
        if (opaque == 0) return false;
        mean /= opaque; satMean /= opaque;
        double var = 0;
        for (int i = 0; i < pixels; ++i) if (solid[i]) var += (height[i] - mean) * (height[i] - mean);
        float sd = (float)Math.max(.04, Math.sqrt(var / opaque));
        // Normalised relief in [0,1] around the sprite mean (transparent texels take the mean).
        float[] rel = new float[pixels];
        for (int i = 0; i < pixels; ++i) rel[i] = solid[i] ? Math.clamp(.5f + (height[i] - (float)mean) / (4f * sd), 0f, 1f) : .5f;
        int smooth0 = pr.spec & 255, f00 = pr.spec >> 8 & 255, por0 = pr.spec >> 16 & 255;
        float k = pr.relief * Math.min(2.5f, (float)Math.sqrt(Math.max(w, 16) / 16f));          // cap relief on high-resolution art
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            int i = y * w + x, at = (y0 + y) * width + x0 + x;
            if (!hasN) {
                if (!solid[i] || pr.relief <= 0f) n.put(at, NORMAL);
                else {
                    // Sobel with wrap-around (sprites tile); +x along u, +y along v (image down, DirectX convention)
                    float gx = 0, gy = 0;
                    for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx) {
                        int other = Math.floorMod(y + dy, h) * w + Math.floorMod(x + dx, w);
                        float v = solid[other] ? rel[other] : rel[i];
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
            if (!hasS) {
                int c = a.get(at);
                int smooth = smooth0, f0 = f00, por = por0;
                if (solid[i]) {
                    // crevices (low relief) are rougher; raised, brighter texels smoother
                    smooth = Math.clamp(Math.round(smooth0 * (1f + pr.smoothVariation * (rel[i] - .5f) * 2f)), 0, 255);
                    if (pr.oreF0 > 0 && sat(c) > satMean + (pr.oreF0 == IRON_TAG ? .055f : .14f)) {
                        f0 = pr.oreF0;
                        smooth = pr.oreSmooth;
                        por = f0 >= 238 ? 254 : 0;
                    }
                    if (por < 65 && por > 0) por = Math.clamp(Math.round(por * (1.5f - rel[i])), 0, 64);
                }
                s.put(at, spec(smooth, f0, por));
            }
        }
        return true;
    }
}
