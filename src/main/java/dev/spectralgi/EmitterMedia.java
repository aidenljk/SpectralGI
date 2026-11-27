package dev.spectralgi;

import java.nio.ByteBuffer;

/**
 * The medium outside every emissive face (render thread, at upload and snapshot time): a lamp under water emits into
 * that water, so its light paths must start there (the game culls the water faces next to the lamp, the tracer could
 * not find the water otherwise). Written into the four vertex alpha bytes of the emissive quad, like Contacts does for
 * transmissive faces: all 0 = air; kind 3 then the three colour bytes of the water's material word (biome tint) = that
 * water. Unmarked quads keep the vanilla alpha (255 = unknown; the native side then probes the geometry).
 */
final class EmitterMedia {
    private EmitterMedia() {}

    /** quads: the section's packed upload from position 0; section coordinates sx, sy, sz. */
    static void mark(ByteBuffer quads, int count, int sx, int sy, int sz) {
        var client = net.minecraft.client.MinecraftClient.getInstance();
        var world = client.world;
        if (world == null) return;
        var pos = new net.minecraft.util.math.BlockPos.Mutable();
        for (int q = 0; q < count; ++q) {
            int base = q * SectionMesh.QUAD_BYTES;
            if ((quads.getInt(base + 96) & 255) != 5) continue;
            float[] p = new float[12];
            for (int v = 0; v < 4; ++v) for (int a = 0; a < 3; ++a) p[3 * v + a] = quads.getFloat(base + 24 * v + 4 * a);
            // normal of the two traced triangles (v0 v1 v2) and (v0 v2 v3), as the native emitter table builds it
            double ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2], bx = p[6] - p[0], by = p[7] - p[1], bz = p[8] - p[2];
            double cx = p[9] - p[0], cy = p[10] - p[1], cz = p[11] - p[2];
            double nx = (ay * bz - az * by) + (by * cz - bz * cy), ny = (az * bx - ax * bz) + (bz * cx - bx * cz), nz = (ax * by - ay * bx) + (bx * cy - by * cx);
            double length = Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (length < 1e-9) continue;
            nx /= length; ny /= length; nz /= length;
            double wx = sx * 16.0 + .25 * (p[0] + p[3] + p[6] + p[9]) + .05 * nx;
            double wy = sy * 16.0 + .25 * (p[1] + p[4] + p[7] + p[10]) + .05 * ny;
            double wz = sz * 16.0 + .25 * (p[2] + p[5] + p[8] + p[11]) + .05 * nz;
            pos.set(Math.floor(wx), Math.floor(wy), Math.floor(wz));
            int word = 0;
            var fluid = world.getFluidState(pos);
            if (fluid.isIn(net.minecraft.registry.tag.FluidTags.WATER) && wy < pos.getY() + fluid.getHeight(world, pos))
                word = 3 | (net.minecraft.client.color.world.BiomeColors.getWaterColor(world, pos) & 0xFFFFFF) << 8;
            for (int v = 0; v < 4; ++v) quads.put(base + 24 * v + 23, (byte)(word >>> 8 * v));
        }
    }
}
