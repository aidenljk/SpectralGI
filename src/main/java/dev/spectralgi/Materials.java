package dev.spectralgi;

import java.util.Arrays;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteLoader;
import net.minecraft.util.DyeColor;

final class Materials {
    private final int width, height;
    private final int[] byPixel;

    Materials(SpriteLoader.StitchResult atlas) {
        width = atlas.width();
        height = atlas.height();
        byPixel = new int[width * height];
        for (var entry : atlas.regions().entrySet()) {
            String path = entry.getKey().getPath();
            int kind = classify(path.substring(path.lastIndexOf('/') + 1));
            if (kind == 0) continue;
            Sprite sprite = entry.getValue();
            int x = sprite.getX(), y = sprite.getY();
            int endX = Math.min(width, x + sprite.getContents().getWidth());
            int endY = Math.min(height, y + sprite.getContents().getHeight());
            for (int row = y; row < endY; ++row)
                Arrays.fill(byPixel, row * width + x, row * width + endX, kind);
        }
    }

    /** Leaf sprites: kind 4 with the FOLIAGE bit (native scene.cuh foliageTested) when the quad is a cutout (fancy
     *  leaves); in the solid layer (fast leaves) they stay opaque. */
    static final int FOLIAGE = 1 << 8;
    private static final int LEAVES = -1;

    static int classify(String name) {
        if (name.endsWith("_leaves")) return LEAVES;
        if (name.startsWith("water_")) return 3;
        if (name.equals("glass") || name.equals("glass_pane_top")) return 1;
        if (name.equals("tinted_glass")) return 0x53505e02;
        if (name.equals("ice") || name.startsWith("frosted_ice")) return 6;
        if (name.equals("slime_block") || name.startsWith("honey_block")) return 7;
        int marker = name.indexOf("_stained_glass");
        if (marker > 0) {
            DyeColor color = DyeColor.byName(name.substring(0, marker), DyeColor.WHITE);
            return ((color.getEntityColor() & 0xffffff) << 8) | 2;
        }
        // Emitted radiance relative to texture colour. Full blocks emit across the sprite;
        // small fixtures emit only from their bright texels, so they get a higher scale
        // to reach roughly vanilla light reach (torch 14, glowstone 15).
        return switch (name) {
            case "glowstone", "sea_lantern", "redstone_lamp_on", "beacon" -> emitter(5, false);
            case "shroomlight" -> emitter(4.5f, false);
            case "lava_still", "lava_flow" -> emitter(3.5f, false);
            case "torch", "wall_torch" -> emitter(32, true);
            case "soul_torch" -> emitter(20, true);
            case "redstone_torch" -> emitter(8, true);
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

    /** Kind 5; bits 8..15 radiance scale in quarter units; bit 16 = emit from bright texels only. */
    private static int emitter(float scale, boolean masked) {
        return 5 | Math.clamp(Math.round(scale * 4), 1, 255) << 8 | (masked ? 1 << 16 : 0);
    }

    int at(float u, float v, int defaultKind) {
        int x = Math.clamp((int)(u * width), 0, width - 1);
        int y = Math.clamp((int)(v * height), 0, height - 1);
        int m = byPixel[y * width + x];
        if (m == LEAVES) return defaultKind == 4 ? 4 | FOLIAGE : defaultKind;
        return m == 0 ? defaultKind : m;
    }
}
