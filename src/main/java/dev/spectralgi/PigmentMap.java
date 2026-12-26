package dev.spectralgi;

import dev.spectralgi.api.Pigment;

/** Conservative analogues for vanilla textures without a pack-authored specular map.
 * A sample provides the spectral shape. It never replaces the texture's RGB colour. */
final class PigmentMap {
    private PigmentMap() {}

    static Pigment vanilla(String id) {
        if (!id.startsWith("minecraft:block/")) return Pigment.GENERIC;
        String name = id.substring("minecraft:block/".length());
        if (name.endsWith("_concrete")) return Pigment.CONCRETE;
        if (name.endsWith("_concrete_powder")) return Pigment.CINDER_BLOCK;
        if (name.startsWith("tuff_") || name.startsWith("polished_tuff")) return Pigment.TUFF;
        if (name.startsWith("quartz_block_") || name.startsWith("quartz_pillar")) return Pigment.QUARTZ;
        return switch (name) {
            case "oak_leaves", "dark_oak_leaves" -> Pigment.OAK;
            case "spruce_leaves" -> Pigment.SPRUCE;
            case "dead_bush" -> Pigment.DRY_OAK;
            case "hay_block_side", "hay_block_top", "wheat_stage7" -> Pigment.DRY_GRASS;
            case "spruce_planks", "spruce_log_top", "stripped_spruce_log", "stripped_spruce_log_top" -> Pigment.PINE_WOOD;
            case "spruce_log" -> Pigment.WEATHERED_CEDAR;
            case "bricks" -> Pigment.BRICK;
            case "calcite" -> Pigment.CALCITE;
            case "quartz_bricks", "chiseled_quartz_block", "chiseled_quartz_block_top" -> Pigment.QUARTZ;
            case "sand" -> Pigment.SAND;
            case "sandstone", "sandstone_top", "sandstone_bottom", "cut_sandstone", "chiseled_sandstone" -> Pigment.QUARTZ_SAND;
            case "snow", "powder_snow" -> Pigment.SNOW;
            case "coal_block", "black_terracotta" -> Pigment.CARBON_BLACK;
            case "lapis_block" -> Pigment.LAZURITE;
            case "yellow_terracotta" -> Pigment.YELLOW_OCHRE;
            case "red_sand", "red_terracotta", "orange_terracotta" -> Pigment.BURNT_SIENNA;
            case "brown_terracotta" -> Pigment.UMBER;
            case "basalt_side", "basalt_top", "polished_basalt_side", "polished_basalt_top", "smooth_basalt" -> Pigment.BASALT;
            case "tuff", "chiseled_tuff", "chiseled_tuff_top", "chiseled_tuff_bricks",
                    "chiseled_tuff_bricks_top" -> Pigment.TUFF;
            case "sugar_cane", "tall_grass_top", "tall_grass_bottom", "short_grass",
                    "grass_block_top", "grass_block_side_overlay" -> Pigment.GREEN_REED;
            case "poppy", "red_tulip", "orange_tulip" -> Pigment.GERANIUM;
            case "pink_tulip", "pink_petals", "peony_top" -> Pigment.PETUNIA;
            case "dandelion", "sunflower_front" -> Pigment.PANSY;
            default -> Pigment.GENERIC;
        };
    }
}
