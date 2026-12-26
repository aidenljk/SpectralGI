package dev.spectralgi.api;

import java.util.Objects;

/**
 * One atlas region, top row first. Each array contains width * height packed RGBA8 texels with
 * R in the low byte. Albedo is a reference copy. Only specular and normal changes are published.
 * Generated spectra can have an internal metal ID. Preserve texels you do not intend to replace.
 */
public record MaterialTexture(String id, int width, int height, boolean authoredSpecular, boolean authoredNormal,
                              int[] albedo, int[] specular, int[] normal) {
    public MaterialTexture {
        Objects.requireNonNull(id);
        int n = Math.multiplyExact(width, height);
        if (width <= 0 || height <= 0 || albedo.length != n || specular.length != n || normal.length != n)
            throw new IllegalArgumentException("Invalid material dimensions");
    }
    public static int rgba(int r, int g, int b, int a) {
        if (((r | g | b | a) & ~255) != 0) throw new IllegalArgumentException("Expected four bytes");
        return r | g << 8 | b << 16 | a << 24;
    }

    /** LabPBR. Perceptual roughness in [0,1]. F0 codes 230..237 select measured metals. */
    public static int spec(float roughness, int f0, int porosityOrSss, int emission) {
        if (!(roughness >= 0 && roughness <= 1)) throw new IllegalArgumentException("Invalid roughness");
        if (f0 > 237 && f0 < 255) throw new IllegalArgumentException("Reserved F0 code");
        return rgba(Math.round((1 - roughness) * 255), f0, porosityOrSss, emission);
    }

    /**
     * Attach a dry pile fraction to an ordinary solid or cutout quad.
     * This is a material word. All four channels of the LabPBR texture
     * remain available. The separate pigment byte is preserved.
     */
    public static int withSheen(int material, float coverage) {
        if (!(coverage >= 0 && coverage <= 1)) throw new IllegalArgumentException("Invalid pile fraction");
        int kind = material & 255, payload = material & 0xffff00;
        if ((kind != 0 && kind != 4) || (payload != 0 && (payload & 0xff00) != 0x5400))
            throw new IllegalArgumentException("Sheen requires an opaque solid or plain cutout");
        int strength = Math.round(255 * coverage);
        return (material & 0xff0000ff) | (strength == 0 ? 0 : strength << 16 | 0x5400);
    }

    /** Dry coverage on the quad, before texture, shader and wetness overrides. */
    public static float sheen(int material) {
        int kind = material & 255;
        return (kind == 0 || kind == 4) && (material & 0xff00) == 0x5400
                ? (material >>> 16 & 255) / 255f : 0f;
    }

    /** Direction in sprite space. A sign reversal leaves the lobe unchanged. */
    public enum GrainAxis { NONE, U, V }

    /** Set the fraction of rough diffuse return carried by wood fibres.
     *  The pigment and all texture channels survive. Zero removes the finish. */
    public static int withGrain(int material, GrainAxis axis, float fraction) {
        Objects.requireNonNull(axis);
        if (!(fraction >= 0 && fraction <= 1) || axis == GrainAxis.NONE && fraction != 0)
            throw new IllegalArgumentException("Invalid wood grain");
        int kind = material & 255;
        if ((kind != 0 && kind != 4) || (material & 0xffff00) != 0 && grainAxis(material) == GrainAxis.NONE)
            throw new IllegalArgumentException("Wood grain requires an opaque solid or plain cutout");
        int amount = Math.round(255 * fraction);
        int marker = axis == GrainAxis.U ? 0x5600 : 0x5800;
        return (material & 0xff0000ff) | (amount == 0 ? 0 : amount << 16 | marker);
    }

    public static GrainAxis grainAxis(int material) {
        int kind = material & 255;
        if (kind != 0 && kind != 4) return GrainAxis.NONE;
        return switch (material & 0xff00) {
            case 0x5600 -> GrainAxis.U;
            case 0x5800 -> GrainAxis.V;
            default -> GrainAxis.NONE;
        };
    }

    public static float grain(int material) {
        return grainAxis(material) == GrainAxis.NONE ? 0 : (material >>> 16 & 255) / 255f;
    }

    public int at(int x, int y) {
        return Objects.checkIndex(y, height) * width + Objects.checkIndex(x, width);
    }
}
