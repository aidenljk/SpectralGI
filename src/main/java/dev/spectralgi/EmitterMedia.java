package dev.spectralgi;

import java.nio.ByteBuffer;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.color.world.BiomeColors;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;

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
        mark(quads, count, sx, sy, sz, false);
    }

    static void terrain(ByteBuffer quads, int count, int sx, int sy, int sz) {
        mark(quads, count, sx, sy, sz, true);
    }

    private static void mark(ByteBuffer quads, int count, int sx, int sy, int sz, boolean terrain) {
        var client = MinecraftClient.getInstance();
        var world = client.world;
        if (world == null) return;
        var pos = new BlockPos.Mutable();
        var colors = terrain ? new TerrainColors(client, world, sx, sy, sz) : null;
        float[] p = null;
        for (int q = 0; q < count; ++q) {
            int base = q * SectionMesh.QUAD_BYTES;
            int kind = quads.getInt(base + 96) & 255;
            if (kind != 5) {
                if (colors != null) TerrainCodec.restoreTint(quads, base, kind, colors);
                continue;
            }
            if (p == null) p = new float[12];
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
            if (fluid.isIn(FluidTags.WATER) && wy < pos.getY() + fluid.getHeight(world, pos))
                word = 3 | (BiomeColors.getWaterColor(world, pos) & 0xFFFFFF) << 8;
            for (int v = 0; v < 4; ++v) quads.put(base + 24 * v + 23, (byte)(word >>> 8 * v));
        }
    }

    // Only use the game's tint provider on terrain that actually has
    // a single vanilla biome tint. Leave custom layers, emitters and
    // entity geometry alone. Consecutive faces often share an owner.
    private static final class TerrainColors implements TerrainCodec.Tint {
        private final ClientWorld world;
        private final MinecraftClient client;
        private final int ox, oy, oz;
        private final BlockPos.Mutable pos = new BlockPos.Mutable();
        private int last = -1, rgb;

        TerrainColors(MinecraftClient client, ClientWorld world, int sx, int sy, int sz) {
            this.client = client;
            this.world = world;
            ox = sx << 4; oy = sy << 4; oz = sz << 4;
        }

        @Override public int rgb(int x, int y, int z, boolean water) {
            int key = x | (y << 4) | (z << 8) | (water ? 4096 : 0);
            if (key == last) return rgb;
            last = key;
            pos.set(ox + x, oy + y, oz + z);
            var state = world.getBlockState(pos);
            if (water) {
                if (!state.getFluidState().isIn(FluidTags.WATER)) return rgb = -1;
                return rgb = BiomeColors.getWaterColor(world, pos) & 0xffffff;
            }
            if (!state.isIn(BlockTags.LEAVES) && !state.isOf(Blocks.GRASS_BLOCK) && !state.isOf(Blocks.VINE)
                    && !state.isOf(Blocks.SHORT_GRASS) && !state.isOf(Blocks.TALL_GRASS) && !state.isOf(Blocks.FERN)
                    && !state.isOf(Blocks.LARGE_FERN) && !state.isOf(Blocks.POTTED_FERN) && !state.isOf(Blocks.SUGAR_CANE)
                    && !state.isOf(Blocks.LILY_PAD)) return rgb = -1;
            int color = client.getBlockColors().getColor(state, world, pos, 0);
            return rgb = color == -1 ? -1 : color & 0xffffff;
        }
    }
}
