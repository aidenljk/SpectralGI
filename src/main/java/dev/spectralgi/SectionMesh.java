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
    static final int QUAD_BYTES = TerrainCodec.QUAD_BYTES;
    private final ArrayList<byte[]> layers = new ArrayList<>(3);
    int quadCount;
    // Used only on the render thread to decide whether to draw vanilla translucency.
    boolean resident;
    int uploadedQuads;
    int[] promotedCutouts;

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
        int color = format.has(VertexFormatElement.COLOR) ? format.getOffset(VertexFormatElement.COLOR) : -1;
        int normal = format.has(VertexFormatElement.NORMAL) ? format.getOffset(VertexFormatElement.NORMAL) : -1;
        append(TerrainCodec.vanilla(buffer.getBuffer(), count, format.getVertexSizeByte(),
                format.getOffset(VertexFormatElement.POSITION), format.getOffset(VertexFormatElement.UV_0),
                color, normal, layer == RenderLayer.getSolid() ? 0 : 4, atlas::at, atlas.torches));
    }

    void append(byte[] bytes) {
        if (bytes.length == 0) return;
        if (!TerrainCodec.KEEP_BACKS) bytes = TerrainCodec.singleSheets(bytes);
        layers.add(bytes);
        quadCount += bytes.length / QUAD_BYTES;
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
