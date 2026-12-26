package dev.spectralgi;

import dev.spectralgi.api.MaterialTexture.GrainAxis;
import dev.spectralgi.api.ModelSurface;
import dev.spectralgi.api.ModelSurface.Metal;
import dev.spectralgi.api.ModelSurface.Part;
import dev.spectralgi.api.Pigment;

/** One cached pair of material words per supported block. Vanilla cuboids
 * use widths in sixteenths. Edge lengths are invariant under lid rotation,
 * unlike the world-space bounding box or a texture-atlas coordinate. */
record ModelPalette(int body, int small) {
    private static final ModelSurface WOOD = new ModelSurface.Wood(Pigment.PINE_WOOD, GrainAxis.U, .20f);
    private static final ModelSurface BED = new ModelSurface.Fabric(Pigment.WHITE_COTTON, .75f);
    private static final ModelSurface LATCH = new ModelSurface.Conductor(Metal.IRON, .36f);

    @FunctionalInterface interface Selector {
        ModelSurface select(String id, Part part, ModelSurface before);
    }

    static ModelPalette select(String id, Selector selector) {
        ModelSurface base = ModelSurface.PLAIN;
        Part part = null;
        if (id.startsWith("minecraft:") && id.endsWith("_bed")) {
            base = BED;
            part = Part.LEG;
        } else switch (id) {
            case "minecraft:chest", "minecraft:trapped_chest" -> {
                base = WOOD;
                part = Part.LATCH;
            }
            case "minecraft:ender_chest" -> part = Part.LATCH;
            case "minecraft:bell" -> base = new ModelSurface.Conductor(Metal.GOLD, .39f);
            case "minecraft:decorated_pot" -> base = new ModelSurface.Matte(Pigment.BRICK);
        }
        int body = selector.select(id, Part.BODY, base).material();
        int detail = part == null ? body : selector.select(id, part, part == Part.LEG ? WOOD : LATCH).material();
        return new ModelPalette(body, detail);
    }

    int material(float[] quad) { return material(quad, 0); }

    int material(float[] quad, int start) {
        if (body == small) return body;
        // The clasp is 2 x 4 x 1, legs are 3 x 3 x 3. Every case and
        // mattress face has at least one edge longer than four texels.
        final float limit = 4.5f / 16;
        return edge(quad, start, 9) <= limit * limit && edge(quad, start, 27) <= limit * limit ? small : body;
    }

    private static float edge(float[] q, int i, int step) {
        int j = i + step;
        float x = q[i] - q[j], y = q[i+1] - q[j+1], z = q[i+2] - q[j+2];
        return x*x + y*y + z*z;
    }
}
