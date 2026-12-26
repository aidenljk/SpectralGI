package dev.spectralgi.api;

import java.util.Arrays;

/**
 * A sampled three-dimensional precipitation type field. Coordinates use
 * the scene's floating origin and are in blocks. The first point is a
 * sample centre. Trilinear weights blend nearby precipitation types.
 * Beyond the sampled range the nearest face extends outwards.
 *
 * <p>The global rain gradient supplies the intensity. Camera-local weather
 * still controls sky optics. A field can also mask residual surface water
 * after a storm has ended.</p>
 */
public final class PrecipitationField {
    public static final byte DRY = 0, RAIN = 1, SNOW = 2;
    public static final int SIDE = 16, SIZE = SIDE * SIDE * SIDE;
    // Two bits per sample, twelve samples per exactly representable float.
    // Last word has four samples. The whole record is a multiple of four.
    static final int WORDS = (SIZE + 11) / 12, FLOATS = 6 + WORDS;
    private static final int TAG = -73913, VERSION = 1;
    private final float[] data;

    /** Supply SIZE type values, with x changing fastest, then z, then y. */
    public PrecipitationField(float x, float y, float z, float spacing, byte[] types) {
        if (types.length != SIZE) throw new IllegalArgumentException("Expected " + SIZE + " precipitation types");
        data = new float[FLOATS];
        data[0] = TAG;
        data[1] = VERSION;
        data[2] = x;
        data[3] = y;
        data[4] = z;
        data[5] = spacing;
        for (int i = 0; i < types.length; i++) {
            if (types[i] < DRY || types[i] > SNOW) throw new IllegalArgumentException("Invalid precipitation type");
            data[6 + i/12] += types[i] << (2 * (i%12));
        }
        validate(data, 0);
    }

    private PrecipitationField(float[] values, int offset) {
        data = Arrays.copyOfRange(values, offset, offset + FLOATS);
    }

    static PrecipitationField read(float[] values, int offset) {
        validate(values, offset);
        return new PrecipitationField(values, offset);
    }

    static void validate(float[] values, int offset) {
        if (values.length < offset + FLOATS || values[offset] != TAG || values[offset+1] != VERSION)
            throw new IllegalArgumentException("Invalid precipitation field");
        for (int i = 2; i < 5; ++i)
            if (!(Math.abs(values[offset+i]) <= 1e8f)) throw new IllegalArgumentException("Invalid field position");
        float spacing = values[offset+5];
        if (!(spacing >= .25f && spacing <= 256)) throw new IllegalArgumentException("Invalid field spacing");
        for (int j = 0; j < WORDS; ++j) {
            float value = values[offset+6+j];
            int bits = (int)value;
            int limit = j == WORDS-1 ? 255 : 0xffffff;
            if (value != bits || bits < 0 || bits > limit || (bits & (bits >>> 1) & 0x555555) != 0)
                throw new IllegalArgumentException("Invalid precipitation types");
        }
    }

    void store(float[] out, int offset) {
        System.arraycopy(data, 0, out, offset, data.length);
    }

    static void translate(float[] values, int offset, float dx, float dz) {
        values[offset+2] += dx;
        values[offset+4] += dz;
        validate(values, offset);
    }

    public float x() { return data[2]; }
    public float y() { return data[3]; }
    public float z() { return data[4]; }
    public float spacing() { return data[5]; }

    public byte type(int x, int y, int z) {
        if (x < 0 || x >= SIDE || y < 0 || y >= SIDE || z < 0 || z >= SIDE)
            throw new IndexOutOfBoundsException();
        int i = x + SIDE * (z + SIDE * y);
        return (byte)(((int)data[6+i/12] >>> (2*(i%12))) & 3);
    }

    /** Return a normalized local weight for DRY, RAIN or SNOW. */
    public float weight(byte kind, float x, float y, float z) {
        if (kind < DRY || kind > SNOW || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z))
            throw new IllegalArgumentException("Invalid precipitation lookup");
        float u = Math.clamp((x - x()) / spacing(), 0, SIDE-1);
        float v = Math.clamp((y - y()) / spacing(), 0, SIDE-1);
        float w = Math.clamp((z - z()) / spacing(), 0, SIDE-1);
        int a = Math.min((int)u, SIDE-2), b = Math.min((int)v, SIDE-2), c = Math.min((int)w, SIDE-2);
        u -= a;
        v -= b;
        w -= c;
        float fraction = 0;
        for (int j = 0; j < 2; j++) for (int k = 0; k < 2; k++) for (int i = 0; i < 2; i++)
            if (type(a+i, b+j, c+k) == kind)
                fraction += (i == 0 ? 1-u : u) * (j == 0 ? 1-v : v) * (k == 0 ? 1-w : w);
        return Math.min(1, fraction);
    }
}
