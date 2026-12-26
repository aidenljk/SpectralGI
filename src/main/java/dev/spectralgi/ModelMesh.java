package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Packs render-thread model layers into the same 100-byte quads as terrain.
 * Live buffers are borrowed until the next frame. Every snapshot owns a separate mesh. */
final class ModelMesh {
    private static final int QUAD = TerrainCodec.QUAD_BYTES;
    private static final int STEP = 9; // x y z u v r g b a
    private static final int MOTION = 12 * Float.BYTES;
    private static final int RETAIN = 4 << 20;

    /** The dispatcher may switch layers between two vertices. A layer owns one
     * growing array. Only a water mask needs a list of individual positions. */
    static final class Vertices {
        private float[] data = new float[6 * 4 * STEP];
        private int size;

        int count() { return size / STEP; }
        float[] data() { return data; }

        void add(float x, float y, float z) {
            if (size == data.length) data = Arrays.copyOf(data, Math.multiplyExact(size, 2));
            data[size++] = x;
            data[size++] = y;
            data[size++] = z;
            data[size++] = 0;
            data[size++] = 0;
            data[size++] = 1;
            data[size++] = 1;
            data[size++] = 1;
            data[size++] = 1;
        }

        void color(int r, int g, int b, int a) {
            if (size == 0) return;
            data[size - 4] = r / 255f;
            data[size - 3] = g / 255f;
            data[size - 2] = b / 255f;
            data[size - 1] = a / 255f;
        }

        void texture(float u, float v) {
            if (size == 0) return;
            data[size - 6] = u;
            data[size - 5] = v;
        }

        List<float[]> positions() {
            var points = new ArrayList<float[]>(count());
            for (int i = 0; i < size; i += STEP) points.add(new float[]{data[i], data[i+1], data[i+2]});
            return points;
        }
    }

    private ByteBuffer data, prior;
    private double baseX, baseY, baseZ;
    private boolean moving;

    ModelMesh begin(int sx, int sy, int sz) {
        data = reset(data);
        prior = reset(prior);
        baseX = sx * 16.0;
        baseY = sy * 16.0;
        baseZ = sz * 16.0;
        moving = false;
        return this;
    }

    private static ByteBuffer reset(ByteBuffer old) {
        return old == null || old.capacity() > RETAIN ? null : old.clear();
    }

    private static ByteBuffer reserve(ByteBuffer b, int bytes) {
        if (b != null && b.remaining() >= bytes) return b;
        int size = b == null ? Math.max(bytes, 4096) :
                Math.max(Math.addExact(b.position(), bytes), Math.multiplyExact(b.capacity(), 2));
        ByteBuffer result = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        if (b != null) result.put(b.flip());
        return result;
    }

    int count() { return data == null ? 0 : data.position() / QUAD; }
    void truncate(int first) {
        if (first < 0 || first > count()) throw new IllegalArgumentException("Invalid model range");
        if (data != null) data.position(first * QUAD);
    }

    /** Block vertices start at an integer world anchor. Entity vertices start
     * at the eye. Keep the double translation until the section-local cast. */
    void append(float[] f, int start, int material, double x, double y, double z, int[] at, EntityAtlas region) {
        data = reserve(data, QUAD);
        for (int i = start; i < start + 4 * STEP; i += STEP) {
            data.putFloat((float)(x + f[i] - baseX));
            data.putFloat((float)(y + f[i+1] - baseY));
            data.putFloat((float)(z + f[i+2] - baseZ));
            float u = f[i+3], v = f[i+4];
            if (at != null) {
                u = (at[0] + Math.clamp(u, 0f, .99999f) * at[2]) / region.width;
                v = (region.top + at[1] + Math.clamp(v, 0f, .99999f) * at[3]) / region.top;
            }
            data.putFloat(u).putFloat(v);
            int r = Math.clamp(Math.round(f[i+5] * 255), 0, 255);
            int g = Math.clamp(Math.round(f[i+6] * 255), 0, 255);
            int b = Math.clamp(Math.round(f[i+7] * 255), 0, 255);
            data.putInt(0xff000000 | b << 16 | g << 8 | r);
        }
        data.putInt(material);
    }

    /** Consume one owner's previous world positions in order. Save the same
     * quantized points that the device sees, even across a section change. */
    double[] motion(int first, double[] last) {
        int end = count(), faces = end - first;
        if (first < 0 || faces <= 0 || (prior == null ? 0 : prior.position()) != first * MOTION)
            throw new IllegalArgumentException("Expected contiguous model motion");
        boolean known = last != null && last.length == faces * 12;
        double[] now = known ? last : new double[faces * 12];
        prior = reserve(prior, faces * MOTION);
        int k = 0;
        for (int q = first; q < end; q++) for (int i = q * QUAD; i < q * QUAD + 96; i += 24) {
            float x = data.getFloat(i), y = data.getFloat(i+4), z = data.getFloat(i+8);
            float px = known ? (float)(now[k] - baseX) : x;
            float py = known ? (float)(now[k+1] - baseY) : y;
            float pz = known ? (float)(now[k+2] - baseZ) : z;
            moving |= px != x || py != y || pz != z;
            prior.putFloat(px).putFloat(py).putFloat(pz);
            now[k++] = baseX + x;
            now[k++] = baseY + y;
            now[k++] = baseZ + z;
        }
        return now;
    }

    ByteBuffer bytes() {
        if (count() == 0) throw new IllegalStateException("Empty model mesh");
        return data.slice(0, data.position()).order(ByteOrder.nativeOrder());
    }

    /** A zero count clears any motion retained by an unchanged native section. */
    ByteBuffer previous() {
        return moving ? prior.slice(0, prior.position()).order(ByteOrder.nativeOrder()) : null;
    }
}
