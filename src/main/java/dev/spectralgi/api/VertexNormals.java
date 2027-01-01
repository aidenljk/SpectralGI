package dev.spectralgi.api;

/**
 * Optional per-corner shading normals for a captured scene or mesh provider.
 * Use {@link #material} for the quad and {@link #pack} in place of all four
 * vertex tint words. The surface colour comes from the texture. UVs, normal
 * maps and the geometric normals used for transport remain available.
 */
public final class VertexNormals {
    private VertexNormals() {}

    private static final int TAG = 0x006e6000;

    /** True when an ordinary tint word can carry normals without losing a material tag. */
    public static boolean canAttach(int word) {
        return (word & 0x00fffffb) == 0;
    }

    /** Attach to an ordinary unmarked solid or alpha cutout. Keep the pigment byte. */
    public static int material(int word) {
        if (!canAttach(word) && !present(word))
            throw new IllegalArgumentException("Vertex normals require a plain solid or cutout");
        return word | TAG;
    }

    public static boolean present(int word) {
        return (word & 0x00fffffb) == TAG;
    }

    /**
     * Pack a finite, nonzero scene-space vector. Use outward directions for the
     * winding (0,1,2) and (0,2,3). Mark sharp edges by keeping the corner
     * normals on the two faces separate. The high two bits exclude fluid tags.
     */
    public static int pack(double x, double y, double z) {
        double scale = Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z)));
        if (!(scale > 0) || !Double.isFinite(scale))
            throw new IllegalArgumentException("Expected a finite nonzero normal");
        x /= scale;
        y /= scale;
        z /= scale;
        double mul = 511 / Math.sqrt(x*x + y*y + z*z);
        return 0xc0000000 | quantize(x*mul) | quantize(y*mul) << 10 | quantize(z*mul) << 20;
    }

    private static int quantize(double x) {
        return (int)Math.round(x) + 511;
    }
}
