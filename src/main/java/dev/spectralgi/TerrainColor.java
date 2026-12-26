package dev.spectralgi;

/** Linear-light filtering shared by the block and reduced terrain meshes. */
final class TerrainColor {
    private TerrainColor() {}
    private static final double[] LINEAR = new double[256];
    private static final int[] ENCODED = new int[4097];

    static {
        for (int i = 0; i < LINEAR.length; ++i) {
            double s = i / 255.;
            LINEAR[i] = s <= .04045 ? s / 12.92 : Math.pow((s + .055) / 1.055, 2.4);
        }
        for (int i = 0; i < ENCODED.length; ++i) {
            double x = i / 4096.;
            ENCODED[i] = (int)Math.round(255 * (x <= .0031308 ? x * 12.92 : 1.055 * Math.pow(x, 1/2.4) - .055));
        }
    }

    static double linear(int channel) { return LINEAR[channel & 255]; }
    static int encode(double x) {
        return ENCODED[Math.max(0, Math.min(4096, (int)(x * 4096 + .5)))];
    }
}
