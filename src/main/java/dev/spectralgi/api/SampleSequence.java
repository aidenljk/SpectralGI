package dev.spectralgi.api;

/**
 * One scrambled Sobol point of a pixel. Count passes from zero, including
 * resumed passes. Aligned groups of 2^m passes (m up to 16) put one point in
 * each of 2^m equal intervals on every axis. A new scramble starts every
 * 65536 passes. For error estimates use runs with different seeds, since
 * points within a scramble are correlated.
 *
 * <p>Axes 0 to 4 match the native camera. The other axes are available to
 * an extension for its own choices. To avoid correlations, assign each axis
 * to one decision per path. For later bounces, use {@link #seed(int)} to
 * start separate random streams.</p>
 */
public final class SampleSequence {
    public static final int FILM_X = 0, FILM_Y = 1, WAVELENGTH = 2, PUPIL_U = 3, PUPIL_V = 4;
    public static final int LIGHT = 5, COMPONENT = 6, BSDF_U = 7, BSDF_V = 8;
    public static final int INTERFACE_A = 9, INTERFACE_B = 10, DIMENSIONS = 11;

    private static final int[][] COLUMNS = columns();
    private final int index, key, path;

    /**
     * Use {@link SpectralIntegrator.Frame#samples(int,int,int)} for a rendered
     * image. The pixel index is y * width + x, with the bottom row first.
     */
    public SampleSequence(int pixel, int seed, int pass) {
        if (pass < 0) throw new IllegalArgumentException("Negative sample index");
        index = pass & 65535;
        key = mix(pixel * 0x632be5ab ^ mix(seed * 0x85ebca6b + (pass >>> 16)));
        path = mix(pixel * 0x9e3779b9 ^ mix(seed * 0x85ebca6b + pass));
    }

    /** Uniform variate on the 24-bit grid in [0,1). Repeated reads agree. */
    public float value(int axis) {
        if (axis < 0 || axis >= DIMENSIONS) throw new IllegalArgumentException("Invalid sample axis " + axis);
        int[] columns = COLUMNS[axis];
        int x = 0;
        for (int bits = index; bits != 0; bits &= bits - 1) x ^= columns[Integer.numberOfTrailingZeros(bits)];
        int salt = mix(key + 0x9e3779b9 * (axis + 1));
        x = x * (2 * salt + 1) + salt;
        x ^= x * 0x68bc21ea;
        x *= 0x967a889b;
        x ^= x * 0x9e3779ba;
        return (Integer.reverse(x) >>> 8) * 0x1.0p-24f;
    }

    /**
     * A deterministic 32-bit seed per stream, for example a wavelength
     * lane or a roulette stream. Unlike value(), this is not stratified.
     */
    public int seed(int stream) {
        return mix(path ^ mix(0x6a09e667 + stream));
    }

    /** A repeatable uniform draw in [0,1) for a stream and event number. */
    public static double random(int streamSeed, int event) {
        return Integer.toUnsignedLong(mix(streamSeed + event * 0x9e3779b9)) * 0x1.0p-32;
    }

    private static int mix(int x) {
        x ^= x >>> 16;
        x *= 0x7feb352d;
        x ^= x >>> 15;
        x *= 0x846ca68b;
        return x ^ (x >>> 16);
    }

    // Same polynomial coefficients and initial odd numerators as
    // native/transport/detector.h. The first digit is the low bit.
    private static int[][] columns() {
        int[][] c = new int[DIMENSIONS][16];
        for (int k = 0; k < 16; k++) c[FILM_X][k] = 1 << k;
        fill(c[FILM_Y], 0, 1);
        fill(c[WAVELENGTH], 1, 1, 1);
        fill(c[PUPIL_U], 1, 1, 3, 1);
        fill(c[PUPIL_V], 2, 1, 1, 5);
        fill(c[LIGHT], 1, 1, 3, 5, 7);
        fill(c[COMPONENT], 4, 1, 1, 3, 11);
        fill(c[BSDF_U], 2, 1, 1, 1, 15, 23);
        fill(c[BSDF_V], 4, 1, 3, 5, 1, 31);
        fill(c[INTERFACE_A], 7, 1, 3, 7, 3, 25);
        fill(c[INTERFACE_B], 11, 1, 1, 5, 15, 19);
        return c;
    }

    private static void fill(int[] c, int interior, int... initial) {
        int s = initial.length;
        for (int k = 0; k < s; k++) c[k] = Integer.reverse(initial[k]) >>> (31 - k);
        for (int k = s; k < c.length; k++) {
            c[k] = c[k-s] ^ (c[k-s] << s);
            for (int i = 1; i < s; i++) if ((interior & (1 << (i-1))) != 0) c[k] ^= c[k-s+i];
        }
    }
}
