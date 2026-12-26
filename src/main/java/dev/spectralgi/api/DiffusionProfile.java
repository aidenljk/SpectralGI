package dev.spectralgi.api;

import java.util.Optional;

/**
 * Normalized diffusion on connected opaque quads. Scales are distances in
 * blocks at 610, 550 and 460 nm. They set the two radial falloff lengths
 * (d and 3d), not the mean distance. The renderer interpolates the knots
 * at each wavelength. A masked profile uses LabPBR specular blue 65..255
 * to modulate the weight. A metal texel always stays local.
 *
 * Values travel with the material word in a capture. Matching words share
 * a chart across compatible edges, including across section boundaries.
 * Use {@link #attached(int)} to inspect the quantized values. Custom words
 * reserve the pigment byte, so use the graphics program for pigment edits.
 */
public record DiffusionProfile(double red, double green, double blue, double strength, boolean masked) {
    public static final double MIN_SCALE = 1.0 / 512, MAX_SCALE = 0.25;
    static final int MATERIAL = 9;
    private static final int AUTHORED = 7, FIRST = 7;

    public DiffusionProfile {
        if (!valid(red) || !valid(green) || !valid(blue) || !(strength >= 0 && strength <= 1))
            throw new IllegalArgumentException("Diffusion scales must be in [1/512, 1/4] and strength in [0, 1]");
    }

    private static boolean valid(double d) { return d >= MIN_SCALE && d <= MAX_SCALE; }

    // Six bits per scale, eight steps per octave. Red codes start at 7
    // so the old profile IDs in bits 8..15 can never match a custom word.
    private static int encode(double d) {
        return FIRST + (int)Math.round(8 * Math.log(d / MIN_SCALE) / Math.log(2));
    }

    private static double decode(int code) {
        return MIN_SCALE * Math.pow(2, (code - FIRST) / 8.0);
    }

    /**
     * Material for a hand-built solid quad. Scales round to within 4.43%
     * and the strength to the nearest multiple of 1/31. A zero weight
     * keeps scattering local. Cutouts use their ordinary material.
     */
    public int material() {
        int weight = (int)Math.round(strength * 31);
        return MATERIAL | (masked ? 1 << 8 : 0) | (weight & 16) << 5 | encode(red) << 10
                | encode(green) << 16 | encode(blue) << 22 | (weight & 15) << 28;
    }

    // Match diffusion::mask in native/diffusion_material.cuh. On a solid
    // chart the layer slot carries half of the normalized LabPBR mask.
    static float queryMask(int material, int metal, float layer) {
        if ((material & 255) != MATERIAL || metal != 0) return 0;
        int id = (material >>> 8) & 255;
        if (id != AUTHORED && (id < (FIRST << 2) || (id & 1) == 0)) return 1;
        return (int)(Math.clamp(2 * layer, 0f, 1f) * 255 + .5f) / 255f;
    }

    /** Empty for built-in profiles, other materials and invalid encodings. */
    public static Optional<DiffusionProfile> attached(int material) {
        int r = material >>> 10 & 63, g = material >>> 16 & 63, b = material >>> 22 & 63;
        if ((material & 255) != MATERIAL || r < FIRST || g < FIRST || b < FIRST) return Optional.empty();
        int weight = material >>> 28 | material >>> 5 & 16;
        return Optional.of(new DiffusionProfile(decode(r), decode(g), decode(b),
                weight / 31.0, (material & 256) != 0));
    }
}
