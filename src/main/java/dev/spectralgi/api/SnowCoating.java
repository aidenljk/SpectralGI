package dev.spectralgi.api;

/**
 * Fine snow on exposed surfaces and foliage. One millimetre of snow water
 * equivalent is one kilogram of ice per square metre. Optical radius is
 * the radius of spheres with the same ice surface area per unit mass.
 * This is a surface treatment. It adds no blocks or collision geometry.
 */
public record SnowCoating(float waterEquivalent, float radiusMicrons) {
    static final int FLOATS = 2;

    public SnowCoating {
        if (!(waterEquivalent >= 0 && waterEquivalent <= 8 &&
                radiusMicrons >= 40 && radiusMicrons <= 2000))
            throw new IllegalArgumentException("Expected 0..8 mm water equivalent and 40..2000 micrometres");
    }

    /**
     * Interpolate water equivalent and total grain surface area. A null
     * endpoint means bare ground. The radius of a vanished endpoint has
     * no influence on the other layer. Returns null when no ice remains.
     */
    public static SnowCoating interpolate(SnowCoating a, SnowCoating b, double fraction) {
        if (!(fraction >= 0 && fraction <= 1))
            throw new IllegalArgumentException("Expected a snow interpolation fraction in [0,1]");
        double left = a == null ? 0 : (1-fraction) * a.waterEquivalent;
        double right = b == null ? 0 : fraction * b.waterEquivalent;
        double mass = left + right;
        if (!((float)mass > 0)) return null;
        // Area per unit mass is proportional to reciprocal optical radius.
        double area = (left > 0 ? left / a.radiusMicrons : 0)
                + (right > 0 ? right / b.radiusMicrons : 0);
        return new SnowCoating((float)mass, Math.clamp((float)(mass / area), 40, 2000));
    }

    /** Comma-separated water equivalent and optical radius, or off. */
    public static SnowCoating parse(String text) {
        if ("off".equalsIgnoreCase(text)) return new SnowCoating(0, 100);
        String[] parts = text.split(",", -1);
        if (parts.length != FLOATS) throw new IllegalArgumentException("Expected snow mm,radius or off");
        return new SnowCoating(Float.parseFloat(parts[0]), Float.parseFloat(parts[1]));
    }

    static SnowCoating read(float[] v, int at) {
        return new SnowCoating(v[at], v[at + 1]);
    }

    void store(float[] v, int at) {
        v[at] = waterEquivalent;
        v[at + 1] = radiusMicrons;
    }
}
