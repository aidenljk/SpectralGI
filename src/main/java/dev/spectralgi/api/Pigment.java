package dev.spectralgi.api;

/**
 * USGS diffuse reflectance references. Codes are part of the saved scene format.
 * A block keeps its texture and biome tint. The renderer mixes the reference
 * with a residual spectrum to reproduce the texel under equal-energy white.
 * These absolute reflectances are neither indices of refraction nor BTDFs.
 * See assets/spectralgi/pigments.txt for the record IDs and sample descriptions.
 */
public enum Pigment {
    GENERIC(0),
    OAK(1),
    SPRUCE(2),
    PINE(3),
    DRY_OAK(4),
    DRY_GRASS(5),
    PINE_WOOD(6),
    WEATHERED_CEDAR(7),
    BRICK(8),
    CONCRETE(9),
    CALCITE(10),
    QUARTZ(11),
    SAND(12),
    WET_SAND(13),
    SNOW(14),
    CARBON_BLACK(15),
    MALACHITE(16),
    LAZURITE(17),
    YELLOW_OCHRE(18),
    BURNT_SIENNA(19),
    UMBER(20),
    WHITE_COTTON(21),
    LICHEN(22),
    RUST(23),
    CINDER_BLOCK(24),
    QUARTZ_SAND(25),
    BASALT(26),
    TUFF(27),
    GREEN_REED(28),
    GERANIUM(29),
    PETUNIA(30),
    PANSY(31);

    private static final Pigment[] BY_CODE = new Pigment[32];
    static {
        for (Pigment p : values()) {
            if (BY_CODE[p.code] != null) throw new IllegalStateException("Duplicate pigment code");
            BY_CODE[p.code] = p;
        }
    }
    private final int code;
    Pigment(int code) { this.code = code; }
    public int code() { return code; }

    public static Pigment fromCode(int code) {
        if (code < 0 || code >= BY_CODE.length || BY_CODE[code] == null)
            throw new IllegalArgumentException("Unknown pigment code " + code);
        return BY_CODE[code];
    }

    private static boolean accepts(int material) {
        int kind = material & 255;
        return kind == 0 || kind == 4 || kind == 9 && (material >>> 8 & 255) < 7;
    }

    /** Attach to an ordinary solid, cutout or built-in diffusion profile. Other material words
     * use the high byte for e.g. transmission filters or diffusion chart keys and remain intact. */
    public int apply(int material) {
        if (!accepts(material)) return material;
        if (material >>> 24 != 0 && material >>> 29 != 2) return material;
        return (material & 0xffffff) | (code == 0 ? 0 : (64 + code) << 24);
    }

    /** The ID on the quad. A graphics program can override it per shading point. */
    public static Pigment attached(int material) {
        return accepts(material) && material >>> 29 == 2 ? fromCode(material >>> 24 & 31) : GENERIC;
    }

    /** Reference sample before matching the texel. The table spans 360 through 830 nm. */
    public double reflectance(double nm) {
        if (this == GENERIC) throw new IllegalStateException("No measured reference");
        return Data.SPECTRA.sample(code - 1, nm);
    }

    /** Signed linear RGB under equal energy. Some flowers lie outside the display gamut. */
    public StandardObserver.Rgb referenceRgb() { return StandardObserver.integrate(this::reflectance); }

    private static final class Data {
        static final SpectralTable SPECTRA = new SpectralTable("pigments.csv",
                StandardObserver.MIN_NM, StandardObserver.MAX_NM, columns());
        private static String[] columns() {
            String[] names = new String[BY_CODE.length - 1];
            for (int i = 1; i < BY_CODE.length; i++) names[i - 1] = BY_CODE[i].name();
            return names;
        }
    }
}
