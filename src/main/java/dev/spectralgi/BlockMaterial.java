package dev.spectralgi;

import dev.spectralgi.api.LeafOptics;
import dev.spectralgi.api.Pigment;
import java.util.Map;

/**
 * Encodes material words shared by terrain capture and headless model bakers.
 * Independent of client classes. The render layer is known only after stitching.
 */
public final class BlockMaterial {
    private BlockMaterial() {}

    /** Vanilla block sprite basename (e.g. red_wool) with the generated PBR defaults.
     *  Authored atlas overrides require a capture from the loaded resource pack. */
    public static int vanilla(String name, boolean cutout) {
        String id = "minecraft:block/" + name;
        int material = sprite(classify(name), false, MaterialMap.diffusionProfile(name),
                MaterialMap.finish(name, false), PigmentMap.vanilla(id), LeafOptics.vanilla(id));
        return resolve(material, cutout ? 4 : 0);
    }

    static int sprite(int kind, boolean emits, int diffusion, int finish, Pigment pigment, LeafOptics leaf) {
        if (kind == 0 && !emits && leaf != LeafOptics.NONE) kind = LEAVES;
        // A pack light uses the same geometry, photon and visibility paths as
        // other area lights. Preserve dielectric interfaces and leaf volumes.
        if (emits) {
            if (kind == 0) kind = PACK_LAMP;
            else if ((kind & 255) == 5) kind |= AUTHORED;
        }
        if (kind == 0) kind = diffusion != 0 ? 9 | diffusion << 8 : finish;
        // Defer the cutout bit until the terrain render layer is known.
        return pigment.apply(kind == LEAVES ? leaf.apply(FOLIAGE | 4) & ~4 : kind);
    }

    /** Leaf sprites: kind 4 with the FOLIAGE bit (native scene.cuh foliageTested) when the quad is a cutout (fancy
     *  leaves); in the solid layer (fast leaves) they stay opaque. */
    private static final int FOLIAGE = 1 << 8;
    // Layout flags on foliage only. Keep the optical profile and pigment bytes independent.
    static final int LEAF_MESH = 1 << 9, LEAF_MAP = 1 << 10;

    // A solid twig within a cutout block can share the same placement
    // as its foliage. Only the leaf faces receive the FOLIAGE bit.
    // For baked, unprofiled panels only. The native partitioner can
    // choose a pivot from the whole run even when it spans several cells.
    static final int MODEL_START = 1 << 15;

    static boolean panel(int word) {
        return (word & 0x3ff) == 0x304 || (word & 0xff7ffb) == LEAF_MESH;
    }

    static int leafMap(int m) {
        return (m & 65535) == FOLIAGE ? m | LEAF_MAP : m;
    }

    static int leafCutout(int m, boolean model) {
        if ((m & 0xffffff) != 4) return m;
        return m | FOLIAGE | LEAF_MAP | (model ? LEAF_MESH : 0);
    }
    private static final int LEAVES = -1, PACK_LAMP = -2;
    private static final int AUTHORED = 1 << 17;

    static int classify(String name) {
        if (name.endsWith("_leaves")) return LEAVES;
        if (name.startsWith("water_")) return 3;
        if (name.equals("glass") || name.equals("glass_pane_top")) return 1;
        if (name.equals("tinted_glass")) return 0x53505e02;
        if (name.equals("ice") || name.startsWith("frosted_ice")) return 6;
        if (name.equals("slime_block") || name.startsWith("honey_block")) return 7;
        int marker = name.indexOf("_stained_glass");
        if (marker > 0) {
            int color = DYE.getOrDefault(name.substring(0, marker), 0xF9FFFE);
            return color << 8 | 2;
        }
        // Emitted radiance relative to texture colour. Full blocks emit across the sprite;
        // small fixtures emit only from their bright texels, so they get a higher scale
        // to reach roughly vanilla light reach (torch 14, glowstone 15).
        return switch (name) {
            case "glowstone", "sea_lantern", "redstone_lamp_on", "beacon" -> emitter(5, false);
            case "shroomlight" -> emitter(4.5f, false);
            case "lava_still", "lava_flow" -> emitter(3.5f, false);
            case "torch", "wall_torch" -> torch(32);
            case "soul_torch", "soul_wall_torch" -> torch(20);
            case "redstone_torch", "redstone_wall_torch" -> torch(8);
            case "lantern" -> emitter(14, true);
            case "soul_lantern" -> emitter(9, true);
            case "end_rod" -> emitter(12, true);
            case "fire_0", "fire_1", "campfire_fire" -> emitter(10, true);
            case "soul_fire_0", "soul_fire_1", "soul_campfire_fire" -> emitter(7, true);
            case "jack_o_lantern" -> emitter(10, true);
            case "magma" -> emitter(2, true);
            // light sources of a journey beyond the overworld's surface: portals, lit berries, lichen, furnaces
            case "nether_portal" -> emitter(1.25f, false);
            case "cave_vines_lit", "cave_vines_plant_lit" -> emitter(9, true);
            case "glow_lichen" -> emitter(1, false);
            case "crying_obsidian" -> emitter(1.5f, true);
            case "furnace_front_on", "blast_furnace_front_on", "smoker_front_on" -> emitter(6, true);
            case "campfire_log_lit" -> emitter(4, true);
            default -> name.endsWith("_froglight_top") || name.endsWith("_froglight_side") ? emitter(5, false)
                    : name.endsWith("copper_bulb_lit") || name.endsWith("copper_bulb_lit_powered") ? emitter(5, false) : 0;
        };
    }

    // Bit 19 of a textured emitter selects the torch mask. A pack's
    // emission map (bit 17) always wins. A uniform lamp owns bits 19..31.
    private static int torch(float scale) { return emitter(scale, true) | 1 << 19; }

    /** Kind 5; bits 8..15 radiance scale in quarter units; bit 16 = emit from bright texels only. */
    private static int emitter(float scale, boolean masked) {
        return 5 | Math.clamp(Math.round(scale * 4), 1, 255) << 8 | (masked ? 1 << 16 : 0);
    }

    /** DyeColor.getEntityColor() */
    private static final Map<String, Integer> DYE = Map.ofEntries(Map.entry("white", 0xF9FFFE), Map.entry("orange", 0xF9801D),
            Map.entry("magenta", 0xC74EBD), Map.entry("light_blue", 0x3AB3DA), Map.entry("yellow", 0xFED83D), Map.entry("lime", 0x80C71F),
            Map.entry("pink", 0xF38BAA), Map.entry("gray", 0x474F52), Map.entry("light_gray", 0x9D9D97), Map.entry("cyan", 0x169C9C),
            Map.entry("purple", 0x8932B8), Map.entry("blue", 0x3C44AA), Map.entry("brown", 0x835432), Map.entry("green", 0x5E7C16),
            Map.entry("red", 0xB02E26), Map.entry("black", 0x1D1D21));

    static int resolve(int m, int defaultKind) {
        if (m == 0) return defaultKind;
        if (m == PACK_LAMP) return emitter(5, defaultKind == 4) | AUTHORED;
        if ((m & 255) == 9 && defaultKind != 0) return Pigment.attached(m).apply(defaultKind);
        if ((m & 255) != 0) return m;
        if (defaultKind == 4) return m | 4;
        if (defaultKind != 0) return defaultKind;
        return (m & 0xf9ff) == FOLIAGE ? m & 0xff000000 : m;
    }
}
