package example;

import dev.spectralgi.api.DiffusionProfile;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.SpectralExtension;
import java.util.Optional;

/** Art-directed values in block units. No game classes or per-frame work. */
public final class MineralLight implements SpectralExtension {
    private static final String CALCITE = "minecraft:block/calcite";

    @Override public Optional<DiffusionProfile> diffusion(String sprite, Optional<DiffusionProfile> current) {
        return switch (sprite) {
            case "minecraft:block/quartz_block_side", "minecraft:block/quartz_block_top",
                 "minecraft:block/quartz_block_bottom" ->
                    Optional.of(new DiffusionProfile(.028, .058, .11, .86, false));
            case "minecraft:block/honeycomb_block" ->
                    Optional.of(new DiffusionProfile(.125, .052, .014, .90, false));
            case CALCITE -> Optional.of(new DiffusionProfile(.088, .063, .045, .79, true));
            default -> current;
        };
    }

    @Override public MaterialMode material(String sprite) {
        return sprite.equals(CALCITE) ? MaterialMode.EDIT : MaterialMode.SKIP;
    }

    @Override public void texture(MaterialTexture texture) {
        if (texture.authoredSpecular() || !texture.id().equals(CALCITE)) return;
        // Let bright veins scatter farther into shadow. Preserve the other
        // LabPBR channels, including the emission mask and the metal codes.
        for (int i = 0; i < texture.albedo().length; ++i) {
            int rgb = texture.albedo()[i];
            int luma = ((rgb & 255) + 2 * (rgb >>> 8 & 255) + (rgb >>> 16 & 255)) / 4;
            int mask = 65 + Math.clamp(2 * (luma - 140), 0, 190);
            texture.specular()[i] = (texture.specular()[i] & 0xff00ffff) | mask << 16;
        }
    }
}
