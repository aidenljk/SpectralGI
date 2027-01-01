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
                if (colors != null) {
                    int cell = kind == 4 ? colors.classifyCutout(quads,base) :
                            kind == 0 && TerrainProvider.COMPACT ? colors.classifySolid(quads,base) : -1;
                    TerrainCodec.restoreTint(quads, base, kind, colors, cell);
                }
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
        if (colors != null && colors.runs != null) colors.runs.gather(quads);
    }

    // Only use the game's tint provider on terrain that actually has
    // a single vanilla biome tint. Leave custom layers, emitters and
    // entity geometry alone. Consecutive faces often share an owner.
    private static final class TerrainColors implements TerrainCodec.Tint, CanopyFaces.Cells {
        private final ClientWorld world;
        private final MinecraftClient client;
        private final int ox, oy, oz;
        private final BlockPos.Mutable pos = new BlockPos.Mutable();
        private int last = -1, rgb;
        private int lastOwner = -1, lastModel = -1;
        private TerrainCodec.ModelRuns runs;
        private Object leafBlock;
        private CanopyFaces models;
        private final float[] corners = new float[12];

        TerrainColors(MinecraftClient client, ClientWorld world, int sx, int sy, int sz) {
            this.client = client;
            this.world = world;
            ox = sx << 4; oy = sy << 4; oz = sz << 4;
        }

        @Override public Object leafBlock(int cell) {
            if (cell != lastOwner) {
                lastOwner = cell;
                pos.set(ox+(cell&15),oy+((cell>>4)&15),oz+(cell>>8));
                var state = world.getBlockState(pos);
                leafBlock = state.isIn(BlockTags.LEAVES) ? state.getBlock() : null;
            }
            return leafBlock;
        }

        private void label(ByteBuffer quads, int at, int owner, int role) {
            int cell = owner & 4095;
            if (TerrainProvider.COMPACT) {
                if (runs == null) runs = new TerrainCodec.ModelRuns(quads.limit() / TerrainCodec.QUAD_BYTES);
                runs.add(at / TerrainCodec.QUAD_BYTES,cell,
                        (role & 255) == 0 ? owner >>> CanopyFaces.ORDER_SHIFT : 0);
            } else if (lastModel != cell) role |= BlockMaterial.MODEL_START;
            quads.putInt(at+96,role);
            lastModel = cell;
        }

        int classifySolid(ByteBuffer quads, int at) {
            int material = quads.getInt(at+96);
            if ((material & 0xffffff) != 0) return -1;
            if (models == null && SpectralClient.materials != null)
                models = SpectralClient.materials.leafModels(client);
            if (models == null || !models.maybeSupport(quads,at)) return -1;
            int owner = models.find(quads,at,this);
            if (owner < 0 || (owner & CanopyFaces.SUPPORT) == 0) return -1;
            int cell = owner & 4095;
            label(quads,at,owner,material | BlockMaterial.LEAF_MESH);
            return cell;
        }

        int classifyCutout(ByteBuffer quads, int at) {
            int material = quads.getInt(at+96);
            boolean plain = (material & 0xffffff) == 4;
            if (!plain && (!BlockMaterial.panel(material) || (quads.getInt(at+20) & 0xffffff) == 0xffffff))
                return -1;
            if (models == null && SpectralClient.materials != null)
                models = SpectralClient.materials.leafModels(client);
            int owner = models == null ? -1 : models.find(quads,at,this);
            if (owner >= 0) {
                int cell = owner & 4095;
                if (plain) {
                    int role = (owner & CanopyFaces.SUPPORT) != 0
                            ? material | BlockMaterial.LEAF_MESH : BlockMaterial.leafCutout(material,true);
                    label(quads,at,owner,role);
                }
                return cell;
            }
            if (!plain) return -1;
            // Untagged or dynamic models can still use an arbitrary
            // sprite. The owning block is the last available hint.
            int cell = TerrainCodec.ownerCell(quads,at);
            if (cell < 0 || leafBlock(cell) == null) return cell;
            for (int i = 0; i < 4; ++i) for (int j = 0; j < 3; ++j)
                corners[3*i+j] = quads.getFloat(at+24*i+4*j);
            quads.putInt(at+96,BlockMaterial.leafCutout(material,!TerrainCodec.unitFace(corners)));
            return cell;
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
