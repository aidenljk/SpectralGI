package dev.spectralgi.api;

/**
 * A layer of conservative grey fog. Extinction is inverse blocks. Density
 * is constant up to baseY and falls by a factor e every falloff blocks
 * above it. The mean scattering cosine is in [-.98, .98]. The participating
 * region extends 512 blocks from the eye and excludes closed materials.
 */
public record HeightFog(float extinction, float baseY, float falloff, float anisotropy) {
    static final int FLOATS = 4;

    public HeightFog {
        if (!(extinction >= 0 && extinction <= 10 && Math.abs(baseY) <= 1e6f &&
                falloff >= .01f && falloff <= 1e6f && Math.abs(anisotropy) <= .98f))
            throw new IllegalArgumentException("Invalid height fog coefficients");
    }

    /** Decimal coefficients in camera order, or off. */
    public static HeightFog parse(String specification) {
        if ("off".equalsIgnoreCase(specification)) return new HeightFog(0, 64, 8, .75f);
        String[] parts = specification.split(",", -1);
        if (parts.length != FLOATS) throw new IllegalArgumentException("Expected density,baseY,falloff,g or off");
        return new HeightFog(Float.parseFloat(parts[0]), Float.parseFloat(parts[1]),
                Float.parseFloat(parts[2]), Float.parseFloat(parts[3]));
    }

    static HeightFog read(float[] v, int at) {
        return new HeightFog(v[at], v[at + 1], v[at + 2], v[at + 3]);
    }

    void store(float[] v, int at) {
        v[at] = extinction;
        v[at + 1] = baseY;
        v[at + 2] = falloff;
        v[at + 3] = anisotropy;
    }
}
