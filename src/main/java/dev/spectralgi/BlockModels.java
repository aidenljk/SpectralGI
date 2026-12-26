package dev.spectralgi;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.PriorityQueue;

import net.minecraft.block.Block;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.block.entity.BedBlockEntityRenderer;
import net.minecraft.client.render.block.entity.BellBlockEntityRenderer;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.render.block.entity.ChestBlockEntityRenderer;
import net.minecraft.client.render.block.entity.DecoratedPotBlockEntityRenderer;
import net.minecraft.client.render.block.entity.ShulkerBoxBlockEntityRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.ChunkStatus;

/**
 * Standalone models omitted by the terrain mesh. Query loaded client chunks
 * in all directions so that a mirror can see objects behind the camera.
 * Only ask known opaque or cutout renderers for geometry. In particular,
 * fonts, multi-pass banner patterns and portals keep the game's draw.
 */
final class BlockModels {
    private BlockModels() {}

    static boolean enabled = Settings.flag("blockModels", true);
    static int liveLimit = Settings.integer("liveBlockModelLimit", 128, 0, 4096);
    private static boolean warned;
    private static final IdentityHashMap<Block, ModelPalette> palettes = new IdentityHashMap<>();

    static void reload() {
        palettes.clear();
        warned = false;
    }

    private static ModelPalette palette(Block block) {
        return palettes.computeIfAbsent(block, b -> ModelPalette.select(
                Registries.BLOCK.getId(b).toString(), GraphicsBridge::modelSurface));
    }

    private static Class<?> expected(BlockEntityType<?> type) {
        if (type == BlockEntityType.CHEST || type == BlockEntityType.TRAPPED_CHEST ||
            type == BlockEntityType.ENDER_CHEST) return ChestBlockEntityRenderer.class;
        if (type == BlockEntityType.BED) return BedBlockEntityRenderer.class;
        if (type == BlockEntityType.SHULKER_BOX) return ShulkerBoxBlockEntityRenderer.class;
        if (type == BlockEntityType.DECORATED_POT) return DecoratedPotBlockEntityRenderer.class;
        if (type == BlockEntityType.BELL) return BellBlockEntityRenderer.class;
        return null;
    }

    private record Candidate(BlockEntity block, BlockEntityRenderer<BlockEntity> renderer, double distance) {
        long position() { return block.getPos().asLong(); }
    }

    private static final Comparator<Candidate> BY_POSITION = Comparator.comparingLong(Candidate::position);
    private static final Comparator<Candidate> NEAREST = Comparator.comparingDouble(Candidate::distance).thenComparing(BY_POSITION);

    /** Limit the work of a live frame in storage rooms. Stable spatial order
     * avoids reshuffling all the recorded corners when the camera moves. */
    static void capture(MinecraftClient client, Vec3d eye, float tick, int range, boolean live,
                        List<EntityCapture.Model> models) {
        if (!enabled || (live && liveLimit == 0)) return;
        var world = client.world;
        var chunks = world.getChunkManager();
        var dispatcher = client.getBlockEntityRenderDispatcher();
        var nearest = new PriorityQueue<>(NEAREST.reversed());
        int minX = (int)Math.floor((eye.x - range) / 16), maxX = (int)Math.floor((eye.x + range) / 16);
        int minZ = (int)Math.floor((eye.z - range) / 16), maxZ = (int)Math.floor((eye.z + range) / 16);
        for (int x = minX; x <= maxX; ++x) for (int z = minZ; z <= maxZ; ++z) {
            var chunk = chunks.getChunk(x, z, ChunkStatus.FULL, false);
            if (chunk == null) continue;
            for (BlockEntity block : chunk.getBlockEntities().values()) {
                var type = block.getType();
                Class<?> wanted = expected(type);
                if (wanted == null || block.isRemoved() || block.getWorld() != world) continue;
                var p = block.getPos();
                double d = eye.squaredDistanceTo(p.getX() + .5, p.getY() + .5, p.getZ() + .5);
                if (d > (double)range * range || !type.supports(block.getCachedState())) continue;
                var renderer = dispatcher.get(block);
                if (renderer == null || renderer.getClass() != wanted) continue;
                var item = new Candidate(block, renderer, d);
                if (live && nearest.size() == liveLimit) {
                    if (NEAREST.compare(item, nearest.element()) >= 0) continue;
                    nearest.remove();
                }
                nearest.add(item);
            }
        }
        if (nearest.isEmpty()) return;
        var selected = new ArrayList<>(nearest);
        selected.sort(BY_POSITION);
        for (var item : selected) {
            var block = item.block();
            var p = block.getPos();
            var stack = new MatrixStack();
            // Keep local vertices independent of the moving camera. Even a one-ulp
            // camera round trip would invalidate a stationary acceleration structure.
            var output = new EntityCapture.Recorder(Vec3d.of(p));
            try {
                // Call the model directly. The world dispatcher owns the later
                // raster pass and may already be showing a traced frame.
                item.renderer().render(block, tick, stack, output, 0xF000F0, OverlayTexture.DEFAULT_UV);
                if (output.complete()) {
                    output.palette = palette(block.getCachedState().getBlock());
                    models.add(new EntityCapture.Model(block, output));
                }
            } catch (RuntimeException | LinkageError failure) {
                if (!warned) SpectralClient.LOG.warn("Block model at {} left to the game", p, failure);
                warned = true;
            }
        }
    }
}
