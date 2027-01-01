package dev.spectralgi;

import dev.spectralgi.mixin.ModelChoices;
import dev.spectralgi.mixin.ModelParts;
import dev.spectralgi.mixin.SpriteImage;
import java.util.ArrayList;
import net.minecraft.block.BlockState;
import net.minecraft.client.render.model.BakedModel;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.Block;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.model.BakedQuad;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.Sprite;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;

/** Built on the render thread once for a stitched atlas and world.
 * The actual terrain buffers still supply all visibility and geometry.
 * This index can only identify faces that are already in those buffers. */
final class CanopyModels {
    private static final Direction[] SIDES = {null, Direction.DOWN, Direction.UP,
            Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
    private final Map<Sprite, Boolean> opaque = new IdentityHashMap<>();
    private final CanopyFaces faces = new CanopyFaces();
    private final Random variant = Random.create(0);
    private int skipped;

    static CanopyFaces capture(MinecraftClient client) {
        long start = System.nanoTime();
        CanopyModels models = new CanopyModels();
        for (var block : Registries.BLOCK) {
            if (models.faces.full()) break;
            if (!block.getDefaultState().isIn(BlockTags.LEAVES)) continue;
            try {
                models.visit(client, block);
            } catch (RuntimeException | LinkageError e) {
                // Some dynamic models require a live render context.
                // Unrecognised faces retain the ordinary cell lookup.
                ++models.skipped;
            }
        }
        if (Boolean.getBoolean("spectralgi.detailTimings"))
            SpectralClient.LOG.info("Baked foliage faces={} skipped={} buildUs={}",
                    models.faces.size(), models.skipped, (System.nanoTime()-start)/1000);
        return models.faces;
    }

    private void visit(MinecraftClient client, Block block) {
        var manager = client.getBlockRenderManager().getModels();
        var seen = new IdentityHashMap<BakedQuad,Boolean>();
        for (var state : block.getStateManager().getStates()) {
            if (faces.full() || seen.size() >= 32768) break;
            inspect(state, manager.getModel(state), seen, 0);
        }
    }

    private void inspect(BlockState state, BakedModel model, Map<BakedQuad, Boolean> seen, int depth) {
        if (depth >= 8 || faces.full() || seen.size() >= 32768) return;
        if (model instanceof ModelChoices weighted) {
            for (var choice : weighted.spectralgi$choices())
                inspect(state, choice.data(), seen, depth+1);
        } else if (model instanceof ModelParts multi) {
            for (var part : multi.spectralgi$parts()) if (part.getLeft().test(state))
                inspect(state, part.getRight(), seen, depth+1);
        } else {
            // Classify closed box corners across all seven culling lists.
            // Never combine alternative models when counting a joint.
            var quads = new ArrayList<BakedQuad>();
            for (var side : SIDES) {
                variant.setSeed(0);
                quads.addAll(model.getQuads(state, side, variant));
            }
            if (!quads.isEmpty()) register(state.getBlock(), quads, seen);
        }
    }

    private void register(Block block, List<BakedQuad> quads, Map<BakedQuad, Boolean> seen) {
        Map<Corner,Integer> corners = null;
        for (BakedQuad q : quads) {
            if (seen.put(q,Boolean.TRUE) != null) continue;
            int[] data = q.getVertexData();
            if (data.length != 32) continue;
            float[] p = new float[12];
            for (int i=0; i<4; ++i)
                for (int d=0; d<3; ++d) p[3*i+d] = Float.intBitsToFloat(data[8*i+d]);
            if (TerrainCodec.unitFace(p)) continue;
            boolean support = false;
            if (!q.hasColor() && opaque.computeIfAbsent(q.getSprite(), CanopyModels::opaque)) {
                if (corners == null) corners = joints(quads);
                support = true;
                for (int i=0; i<4; ++i)
                    support &= corners.getOrDefault(new Corner(q,i),0) >= 3;
            }
            faces.add(block, data, support);
            if (faces.full()) return;
        }
    }

    // Untinted, fully opaque box faces can be bark on a cutout block.
    // A card with a second winding only has two faces at each corner.
    private record Corner(Sprite sprite, int x, int y, int z) {
        Corner(BakedQuad q, int i) {
            this(q.getSprite(), q.getVertexData()[8*i], q.getVertexData()[8*i+1], q.getVertexData()[8*i+2]);
        }
    }

    private static Map<Corner,Integer> joints(List<BakedQuad> quads) {
        Map<Corner,Integer> corners = new HashMap<>();
        for (var q : quads) if (!q.hasColor() && q.getVertexData().length == 32)
            for (int i=0; i<4; ++i) corners.merge(new Corner(q,i), 1, Integer::sum);
        return corners;
    }

    private static boolean opaque(Sprite sprite) {
        var contents = sprite.getContents();
        NativeImage image = ((SpriteImage)(Object)contents).spectralgi$image();
        if (image.getFormat() != NativeImage.Format.RGBA || image.getWidth() != contents.getWidth()
                || image.getHeight() != contents.getHeight()) return false;
        for (int y=0; y<image.getHeight(); ++y) for (int x=0; x<image.getWidth(); ++x)
            if (image.getColor(x,y) >>> 24 != 255) return false;
        return true;
    }
}
