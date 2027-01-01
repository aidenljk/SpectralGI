package dev.spectralgi;

import static dev.spectralgi.TerrainColor.encode;
import static dev.spectralgi.TerrainColor.linear;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.IdentityHashMap;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.color.world.BiomeColors;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.WorldChunk;

/** Resolve a top and representative side once per block state, including the active resource pack.
 * Only runs on the render thread. The atlas mirror is the one used for the exact mesh. */
final class HorizonPalette {
    private record Face(int rgb, int tint) { }
    private final IdentityHashMap<BlockState, Face> faces = new IdentityHashMap<>();
    private final IdentityHashMap<BlockState, Face> sides = new IdentityHashMap<>();
    private final Random random = Random.create(0);
    private static final int DEPTH = 24;
    private static final double[] ABSORB = {.30, .085, .045}, PLAINS = {3.010, 1.704, .2549};
    private final BlockPos.Mutable cursor = new BlockPos.Mutable();

    private final HashMap<String, BlockState> blocks = new HashMap<>();
    private final HashMap<String, Biome> biomes = new HashMap<>();
    private final int[] colors = new int[256];
    private final int[] walls = new int[256];
    private final long[] roofs = new long[256];

    void clear() { faces.clear(); sides.clear(); blocks.clear(); biomes.clear(); }

    // floor(maxSide / 32) can leave up to 63 samples along either axis.
    private final ByteBuffer image = ByteBuffer.allocateDirect(64 * 64 * 4);

    /** Alpha-tested mean in linear light. Limit work for large HD packs. */
    private int average(Sprite sprite, boolean leaves) {
        if (sprite == null) return -1;
        int x = sprite.getX(), y = sprite.getY();
        int w = sprite.getContents().getWidth(), h = sprite.getContents().getHeight();
        int width = SpectralClient.tracedAtlasWidth, height = SpectralClient.tracedAtlasHeight;
        if (w <= 0 || h <= 0 || x < 0 || y < 0 || x > width - w || y > height - h)
            return -1;
        double r = 0, g = 0, b = 0;
        int count = 0, samples = 0;
        int step = Math.max(1, Math.max(w,h) / 32);
        NativeBridge.copyAlbedo(width, height, x, y, w, h, step, image);
        for (int v = 0; v < h; v += step) for (int u = 0; u < w; u += step) {
            int p = samples * 4;
            ++samples;
            if ((image.get(p+3) & 255) < 96) continue;
            r += linear(image.get(p));
            g += linear(image.get(p+1));
            b += linear(image.get(p+2));
            ++count;
        }
        if (count == 0) return -1;
        // Resolve the gaps of an opaque proxy against the darker interior of the canopy.
        double scale = (leaves ? .25 + .75 * count / samples : 1.) / count;
        return encode(r*scale) << 16 | encode(g*scale) << 8 | encode(b*scale);
    }

    private Face resolve(BlockState state) {
        return resolve(state, Direction.UP);
    }

    private Face resolve(BlockState state, Direction direction) {
        try {
            var models = MinecraftClient.getInstance().getBlockRenderManager().getModels();
            random.setSeed(0);
            var quads = models.getModel(state).getQuads(state, direction, random);
            var top = quads.isEmpty() ? null : quads.get(0);
            boolean leaves = state.isIn(BlockTags.LEAVES);
            Sprite sprite = top == null ? models.getModelParticleSprite(state) : top.getSprite();
            int tint = top == null ? (leaves ? 0 : -1) : top.hasColor() ? top.getColorIndex() : -1;
            return new Face(average(sprite, leaves), tint);
        } catch (RuntimeException error) {
            // Some custom models only support rendering with a live context.
            return new Face(-1, -1);
        }
    }

    private int solid(BlockState state, ClientWorld world, BlockPos p) {
        Face face = faces.get(state);
        if (face == null) { face = resolve(state); faces.put(state, face); }
        return fromFace(face, state, world, p);
    }

    int side(BlockState state, ClientWorld world, BlockPos p) {
        Face face = sides.get(state);
        if (face == null) { face = resolve(state, Direction.NORTH); sides.put(state, face); }
        return fromFace(face, state, world, p);
    }

    private static int fromFace(Face face, BlockState state, ClientWorld world, BlockPos p) {
        if (face.rgb < 0) {
            int fallback = state.getMapColor(world, p).color;
            return fallback == 0 ? 0x706e69 : fallback & 0xffffff;
        }
        if (face.tint < 0) return face.rgb;
        int tint = MinecraftClient.getInstance().getBlockColors().getColor(state, world, p, face.tint);
        return tinted(face, tint);
    }

    private static int tinted(Face face, int tint) {
        if (tint == -1) return face.rgb;
        int rgb = 0;
        for (int shift = 0; shift <= 16; shift += 8)
            rgb |= (((face.rgb >> shift & 255) * (tint >> shift & 255) + 127) / 255) << shift;
        return rgb;
    }

    int color(BlockState state, WorldChunk chunk, ClientWorld world, BlockPos p) {
        if (!state.getFluidState().isIn(FluidTags.WATER) || !state.getBlock().getDefaultState().getFluidState().isIn(FluidTags.WATER))
            return solid(state, world, p);
        int tint = BiomeColors.getWaterColor(world, p);
        // Two-way column approximation only for the opaque distant proxy. Near
        // water always samples the dielectric interface and the actual path.
        int floor = 0, depth = 1;
        cursor.set(p.getX(), p.getY(), p.getZ());
        for (; depth <= DEPTH && p.getY()-depth >= world.getBottomY(); ++depth) {
            BlockState below = chunk.getBlockState(cursor.setY(p.getY()-depth));
            if (!below.getFluidState().isIn(FluidTags.WATER)) {
                if (!below.isAir()) floor = solid(below, world, cursor);
                break;
            }
        }
        return water(tint, floor, depth);
    }

    private static int water(int tint, int floor, int depth) {
        int color = HorizonTile.WATER;
        for (int i = 0; i < 3; ++i) {
            int shift = 16 - i * 8;
            double t = linear(tint >> shift);
            double sigma = ABSORB[i] * Math.max(.35, Math.min(4, -Math.log(Math.max(.002, t)) / PLAINS[i]));
            double tr = Math.exp(-sigma * 2.1 * (depth - .125));
            double albedo = linear(floor >> shift) * .72 * tr + .038 * t * (1 - tr);
            color |= encode(albedo) << shift;
        }
        return color;
    }

    // Never ask the active world for blocks or tints outside its loaded area.
    private BlockState storedBlock(String name) {
        if (name == null) return null;
        BlockState state = blocks.get(name);
        if (state == null) {
            var key = Identifier.tryParse(name);
            if (key == null) return null;
            var block = Registries.BLOCK.getOrEmpty(key);
            if (block.isEmpty()) return null;
            state = block.get().getDefaultState();
            blocks.put(name, state);
        }
        return state;
    }

    private Biome storedBiome(ClientWorld world, String name) {
        if (name == null) return null;
        Biome biome = biomes.get(name);
        if (biome == null) {
            var key = Identifier.tryParse(name);
            if (key == null) return null;
            biome = world.getRegistryManager().get(RegistryKeys.BIOME).getOrEmpty(key).orElse(null);
            if (biome != null) biomes.put(name,biome);
        }
        return biome;
    }

    private int storedSolid(BlockState block, Biome biome, int x, int z) {
        if (block == null) return 0x706e69;
        Face face = faces.computeIfAbsent(block,this::resolve);
        if (face.rgb < 0) return 0x706e69;
        if (face.tint < 0) return face.rgb;
        int tint;
        if (block.isOf(Blocks.SPRUCE_LEAVES)) tint = 0x619961;
        else if (block.isOf(Blocks.BIRCH_LEAVES)) tint = 0x80a755;
        else if (block.isIn(BlockTags.LEAVES)) tint = biome == null ? 0x59ae30 : biome.getFoliageColor();
        else tint = biome == null ? 0x91bd59 : biome.getGrassColorAt(x,z);
        return tinted(face,tint);
    }

    DistantTile stored(ClientWorld world, StoredSurface surface) {
        for (int i = 0; i < 256; ++i) {
            if (surface.height[i] == HorizonTile.EMPTY) continue;
            var state = storedBlock(surface.blocks[i]);
            var biome = storedBiome(world,surface.biomes[i]);
            int x = surface.x * 16 + (i & 15), z = surface.z * 16 + (i >> 4);
            if (state != null && state.getFluidState().isIn(FluidTags.WATER)) {
                int d = surface.depth[i];
                int floor = d == 0 ? 0 : storedSolid(storedBlock(surface.floors[i]),biome,x,z);
                colors[i] = water(biome == null ? 0x3f76e4 : biome.getWaterColor(),floor,d == 0 ? DEPTH+1 : d);
            } else colors[i] = storedSolid(state,biome,x,z);
            BlockState inside = storedBlock(surface.interior[i]);
            walls[i] = inside != null && inside.isOpaque() && inside.getFluidState().isEmpty()
                    ? storedSolid(inside,biome,x,z) : colors[i];
            var roof = surface.roofs == null ? null : surface.roofs[i];
            roofs[i] = roof == null ? 0 : DistantTile.span(roof.base(),roof.height(),
                    storedSolid(storedBlock(roof.block()),biome,x,z),1);
        }
        return new DistantTile(surface.x,surface.z,true,new DistantTile.Surface() {
            public int height(int u, int v) { return surface.height[u+v*16]; }
            public int color(int u, int v) { return colors[u+v*16]; }
            public int interior(int i) { return walls[i]; }
            public long span(int i) { return roofs[i]; }
        });
    }
}
