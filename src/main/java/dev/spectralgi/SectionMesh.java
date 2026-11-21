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
        for (int q = 0, base = in.position(); q < count; ++q) {
            float sumU = 0, sumV = 0;
            for (int i = 0; i < 4; ++i, base += stride) {
                out.putLong(in.getLong(base + pos));
                out.putInt(in.getInt(base + pos + 8));
                float u = in.getFloat(base + uv), v = in.getFloat(base + uv + 4);
                out.putFloat(u).putFloat(v);
                sumU += u;
                sumV += v;
                int rgba = col < 0 ? -1 : in.getInt(base + col);
                // Remove the scalar vanilla face/AO term on uncolored geometry.
                // Preserve chromatic biome tints on water, grass and foliage.
                if ((rgba & 255) == ((rgba >>> 8) & 255) && (rgba & 255) == ((rgba >>> 16) & 255))
                    rgba |= 0xffffff;
                out.putInt(rgba);
            }
            out.putInt(atlas.at(sumU * .25f, sumV * .25f, ordinary));
        }
        layers.add(bytes);
        quadCount += count;
    }

    void write(ByteBuffer staging) {
        staging.clear();
        for (byte[] layer : layers) staging.put(layer);
        staging.flip();
    }
}
