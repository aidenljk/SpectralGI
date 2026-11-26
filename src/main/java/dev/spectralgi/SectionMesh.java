package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import net.minecraft.client.render.BuiltBuffer;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormatElement;

/** Immutable after Minecraft publishes the rebuilt ChunkData. Storage follows that ChunkData's lifetime. */
public final class SectionMesh {
    static final int QUAD_BYTES = 100;
    private final ArrayList<byte[]> layers = new ArrayList<>(3);
    int quadCount;
    // Used only on the render thread to decide whether to draw vanilla translucency.
    boolean resident;

    public interface Owner {
        SectionMesh spectralgi$mesh();
    }

    public void capture(RenderLayer layer, BuiltBuffer buffer) {
        var data = buffer.getDrawParameters();
        VertexFormat format = data.format();
        Materials atlas = SpectralClient.materials;
        if (atlas == null || data.mode() != VertexFormat.DrawMode.QUADS
                || !format.has(VertexFormatElement.POSITION) || !format.has(VertexFormatElement.UV_0)) return;
        int count = data.vertexCount() / 4;
        if (count == 0) return;
        byte[] bytes = new byte[Math.multiplyExact(count, QUAD_BYTES)];
        ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        ByteBuffer in = buffer.getBuffer().duplicate().order(ByteOrder.nativeOrder());
        int stride = format.getVertexSizeByte(), pos = format.getOffset(VertexFormatElement.POSITION);
        int uv = format.getOffset(VertexFormatElement.UV_0);
        int col = format.has(VertexFormatElement.COLOR) ? format.getOffset(VertexFormatElement.COLOR) : -1;
        int ordinary = layer == RenderLayer.getSolid() ? 0 : 4;
        float[] p = new float[12];
        int[] colors = new int[4];
        for (int q = 0, base = in.position(); q < count; ++q, base += 4 * stride) {
            float sumU = 0, sumV = 0;
            boolean chromatic = false;
            int brightest = 0;
            for (int i = 0; i < 4; ++i) {
                int at = base + i * stride;
                p[3*i] = in.getFloat(at + pos); p[3*i+1] = in.getFloat(at + pos + 4); p[3*i+2] = in.getFloat(at + pos + 8);
                sumU += in.getFloat(at + uv);
                sumV += in.getFloat(at + uv + 4);
                int rgba = col < 0 ? -1 : in.getInt(at + col);
                colors[i] = rgba;
                int r = rgba & 255, g = (rgba >>> 8) & 255, b = (rgba >>> 16) & 255;
                chromatic |= r != g || r != b;
                int c = colors[brightest];
                if (r + g + b > (c & 255) + ((c >>> 8) & 255) + ((c >>> 16) & 255)) brightest = i;
            }
            // Vanilla bakes per-vertex AO and the directional face shade into the vertex
            // colour. The path tracer computes both, so keep only the reflectance part:
            // uncoloured geometry becomes white, and a biome tint (constant per quad) is
            // recovered from its least occluded vertex divided by the face shade.
            int tint = 0xffffff;
            if (chromatic) {
                float shade = faceShade(p);
                int c = colors[brightest];
                tint = channel(c & 255, shade) | channel((c >>> 8) & 255, shade) << 8 | channel((c >>> 16) & 255, shade) << 16;
            }
            int material = atlas.at(sumU * .25f, sumV * .25f, ordinary);
            // The vertex alpha of transmissive blocks is reserved for Contacts (255 = no shared face).
            int kind = material & 255;
            boolean medium = kind == 1 || kind == 2 || kind == 3 || kind == 6;
            for (int i = 0; i < 4; ++i) {
                int at = base + i * stride;
                out.putLong(in.getLong(at + pos));
                out.putInt(in.getInt(at + pos + 8));
                out.putFloat(in.getFloat(at + uv)).putFloat(in.getFloat(at + uv + 4));
                out.putInt((medium ? 0xff000000 : colors[i] & 0xff000000) | tint);
            }
            // Water media absorb according to their biome tint (sRGB, R in the high byte).
            if (material == 3 && chromatic)
                material |= ((tint & 255) << 16 | (tint & 0xff00) | (tint >>> 16) & 255) << 8;
            out.putInt(material);
        }
        layers.add(bytes);
        quadCount += count;
    }

    /** Vanilla directional shade for axis-aligned faces; 1 for diagonal (unshaded cross) quads. */
    private static float faceShade(float[] p) {
        float ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
        float bx = p[9] - p[0], by = p[10] - p[1], bz = p[11] - p[2];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float length = (float)Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (length < 1e-9f) return 1;
        nx = Math.abs(nx / length); float y = ny / length; nz = Math.abs(nz / length);
        if (Math.abs(y) > .99f) return y > 0 ? 1 : .5f;
        if (nz > .99f) return .8f;
        if (nx > .99f) return .6f;
        return 1;
    }

    private static int channel(int value, float shade) {
        return Math.min(255, Math.round(value / shade));
    }

    private Contacts.Index faces;

    /** Faces of transmissive blocks, indexed on first use (render thread only). */
    Contacts.Index faces() {
        if (faces == null) {
            faces = new Contacts.Index();
            int base = 0;
            for (byte[] layer : layers) {
                Contacts.add(faces, ByteBuffer.wrap(layer).order(ByteOrder.nativeOrder()), layer.length / QUAD_BYTES, base);
                base += layer.length;
            }
        }
        return faces;
    }

    /** neighbours: the face indices of the sections at -x, +x, -y, +y, -z, +z (null where unknown). */
    void write(ByteBuffer staging, Contacts.Index[] neighbours) {
        staging.clear();
        for (byte[] layer : layers) staging.put(layer);
        staging.flip();
        Contacts.mark(staging, faces(), neighbours);
    }
}
