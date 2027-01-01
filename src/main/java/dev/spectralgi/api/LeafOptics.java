package dev.spectralgi.api;

/**
 * Paired hemispherical leaf measurements from Hovi and Rautiainen (2022).
 * See assets/spectralgi/leaves.txt for provenance. The material uses T/R to
 * colour the transmitted lobe. The reflected texel and biome tint stay intact.
 */
public enum LeafOptics {
    NONE(0), OAK(1), SPRUCE(2), BIRCH(3), PINE(4), ASPEN(5);

    private static final int MARKER = 0xa0;
    private static final LeafOptics[] TABLE = values();
    private final int code;
    LeafOptics(int code) { this.code = code; }

    public static LeafOptics vanilla(String sprite) {
        return switch (sprite) {
            case "minecraft:block/oak_leaves", "minecraft:block/dark_oak_leaves" -> OAK;
            case "minecraft:block/spruce_leaves" -> SPRUCE;
            case "minecraft:block/birch_leaves" -> BIRCH;
            default -> NONE;
        };
    }

    /** Reads the profile on a two-sided foliage cutout. The pigment ID is independent. */
    public static LeafOptics attached(int material) {
        int code = (material >>> 16 & 255) - MARKER;
        return (material & 0xf9ff) == 0x104 && code > 0 && code < TABLE.length ? TABLE[code] : NONE;
    }

    /** Apply to a foliage cutout. NONE removes the profile. Other materials keep their data. */
    public int apply(int material) {
        if ((material & 0xf9ff) != 0x104) return material;
        if ((material & 0xff0000) != 0 && attached(material) == NONE) return material;
        return (material & 0xff00ffff) | (this == NONE ? 0 : (MARKER + code) << 16);
    }

    /** Reference reflection at 400 to 830 nm before texture and Fresnel modulation. */
    public double reflectance(double nm) { return sample(0, nm); }

    /** Reference transmission on the same grid, averaged over leaf sides. */
    public double transmittance(double nm) { return sample(1, nm); }

    private double sample(int channel, double nm) {
        if (this == NONE) throw new IllegalStateException("No measured leaf profile");
        return Data.SPECTRA.sample(2 * (code - 1) + channel, nm);
    }

    private static final class Data {
        static final SpectralTable SPECTRA = new SpectralTable("leaves.csv", 400, 830, columns());
        private static String[] columns() {
            String[] columns = new String[2 * (TABLE.length - 1)];
            for (int i = 1; i < TABLE.length; i++) {
                if (TABLE[i].code != i) throw new IllegalStateException("Leaf code order");
                columns[2 * i - 2] = TABLE[i].name() + "_R";
                columns[2 * i - 1] = TABLE[i].name() + "_T";
            }
            return columns;
        }
    }
}
