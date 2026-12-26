package dev.spectralgi.api;

import java.util.Objects;

/**
 * A uniform finish for one part of a textured block model. The texture
 * still supplies colour, cutouts and relative highlights. The chosen word
 * travels with the quad in a photo, an animation and a headless replay.
 */
public sealed interface ModelSurface {
    /** The case or mattress, a small chest latch, or a bed leg. */
    enum Part { BODY, LATCH, LEG }

    /** LabPBR conductor IDs, also used for generated bare-metal textures. */
    enum Metal {
        IRON(230), GOLD(231), ALUMINIUM(232), CHROMIUM(233),
        COPPER(234), LEAD(235), PLATINUM(236), SILVER(237);

        private final int id;
        Metal(int id) { this.id = id; }
        public int id() { return id; }
    }

    ModelSurface PLAIN = new Matte(Pigment.GENERIC);

    /** Encoded cutout material for a 100-byte quad. */
    int material();

    record Matte(Pigment pigment) implements ModelSurface {
        public Matte { Objects.requireNonNull(pigment); }
        @Override public int material() { return pigment.apply(4); }
    }

    /** Dry pile coverage in [0,1]. */
    record Fabric(Pigment pigment, float coverage) implements ModelSurface {
        public Fabric {
            Objects.requireNonNull(pigment);
            if (!(coverage >= 0 && coverage <= 1)) throw new IllegalArgumentException("Invalid pile coverage");
        }
        @Override public int material() { return MaterialTexture.withSheen(pigment.apply(4), coverage); }
    }

    /** Axis in model UV space and fraction of rough diffuse return carried by fibres. */
    record Wood(Pigment pigment, MaterialTexture.GrainAxis axis, float fraction) implements ModelSurface {
        public Wood {
            Objects.requireNonNull(pigment);
            if (Objects.requireNonNull(axis) == MaterialTexture.GrainAxis.NONE || !(fraction >= 0 && fraction <= 1))
                throw new IllegalArgumentException("Invalid grain axis or fraction");
        }
        @Override public int material() { return MaterialTexture.withGrain(pigment.apply(4), axis, fraction); }
    }

    /** Measured conductor. Roughness is perceptual as in MaterialTexture.spec().
     * Hue comes from the metal. The original texture modulates brightness. */
    record Conductor(Metal metal, float roughness) implements ModelSurface {
        public Conductor {
            Objects.requireNonNull(metal);
            if (!(roughness >= 0 && roughness <= 1)) throw new IllegalArgumentException("Invalid roughness");
        }
        @Override public int material() {
            return (metal.id + 8) << 24 | Math.round((1 - roughness) * 255) << 16 | 0x5a04;
        }
    }
}
