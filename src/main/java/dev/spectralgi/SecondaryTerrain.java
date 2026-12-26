package dev.spectralgi;

import dev.spectralgi.mixin.TerrainStorage;
import dev.spectralgi.mixin.SectionLookup;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.chunk.ChunkRendererRegionBuilder;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;

/**
 * Fills missing directions for reflections, incoming light and offline captures.
 * Reuse the renderer's worker pool, cancellation and accepted upload callbacks.
 * No raster draw list changes and no chunk loads. Owned by the render thread.
 */
final class SecondaryTerrain {
    static final int BUILDS = Settings.integer("secondaryBuilds", 5, 0, 12);
    static int builds() { return Math.min(48, BUILDS * Film.loadScale()); }
    // 0 leaves the provider untouched. 1 covers the eye and terrain surface. 2 also prepares
    // underground sections and a larger box for photographs, without enlarging the live GAS.
    static int mode = Settings.integer("secondaryTerrain", 1, 0, 2);
    private static final boolean TRACE = Boolean.getBoolean("spectralgi.secondaryLog");
    private static final long BUDGET = 1_200_000; // ns per frame for submitting rebuilds
    private final BlockPos.Mutable cursor = new BlockPos.Mutable();
    private SectionSweep sweep;
    private int accepted;
    private boolean deep;
    private int lastX, lastY, lastZ;
    private long nextScan, start, lastWork;
    private ChunkRendererRegionBuilder cache;

    interface Queue {
        boolean offer(BlockPos origin, boolean empty);
    }

    void clear() {
        sweep = null;
        nextScan = start = lastWork = 0;
        accepted = 0;
        cache = null;
    }

    static boolean enabled() { return BUILDS > 0 && mode > 0; }

    boolean pending() {
        return enabled() && lastWork != 0 && System.nanoTime() - lastWork < 500_000_000L;
    }

    void update(ClientWorld world, WorldRenderer renderer, BlockPos eye, int range, int vertical) {
        if (!enabled()) return;
        var builder = renderer.getChunkBuilder();
        int builds = builds();
        if (builder == null || builder.getToBatchCount() > builds) return;
        var storage = ((TerrainStorage)renderer).spectralgi$storage();
        if (storage == null) return;
        int limit = Math.min(builds, builder.getFreeBufferCount());
        try {
            scan(world, eye, Math.min(range, storage.getViewDistance()), vertical, limit, (p, empty) -> {
                var section = ((SectionLookup)storage).spectralgi$section(p);
                // Storage wraps in X/Z. A slot can be recycled after a teleport.
                if (section == null || !section.getOrigin().equals(p) || !section.needsRebuild()) return false;
                if (empty && section.getData().isEmpty()) return false;
                if (!section.shouldBuild() || !world.getLightingProvider().isLightingEnabled(ChunkSectionPos.from(p)))
                    return false;
                if (cache == null) cache = new ChunkRendererRegionBuilder();
                section.scheduleRebuild(builder, cache);
                section.cancelRebuild(); // acknowledge the flag, as in WorldRenderer.updateChunks
                return true;
            });
        } finally { cache = null; } // Never reuse region snapshots across frames.
    }

    void scan(ClientWorld world, BlockPos eye, int range, int vertical, int limit, Queue tasks) {
        if (limit <= 0) return;
        long now = System.nanoTime();
        int cx = eye.getX() >> 4, cy = eye.getY() >> 4, cz = eye.getZ() >> 4;
        if (sweep == null || sweep.horizontal != range || sweep.vertical != vertical || deep != (mode == 2)
                || Math.abs(cx - lastX) > range || Math.abs(cy - lastY) > vertical || Math.abs(cz - lastZ) > range) {
            clear();
            sweep = new SectionSweep(range, vertical);
            deep = mode == 2;
        }
        if (nextScan != 0 && now - nextScan < 0) return;
        lastX = cx;
        lastY = cy;
        lastZ = cz;
        if (start == 0) start = now;
        var chunks = world.getChunkManager();
        long budget = BUDGET * Film.loadScale();
        int bottom = world.getBottomSectionCoord();
        for (int visited = 0; !sweep.done(deep) && limit > 0; ) {
            int dx = sweep.x(), dz = sweep.z(), x = cx + dx, z = cz + dz;
            var chunk = chunks.getWorldChunk(x, z, false);
            if (chunk == null) {
                sweep.nextColumn();
            } else {
                int top = chunk.getHighestNonEmptySection() + bottom - cy;
                do {
                    int y = cy + sweep.y();
                    boolean test = sweep.wants(top, deep);
                    sweep.next();
                    if (y < bottom || y >= world.getTopSectionCoord()) continue;
                    // Once the raster renderer has visited a cave, a later off-screen edit
                    // there must also invalidate the copy we use for reflections.
                    if (!test && (deep || !Scene.hasSection(x, y, z))) continue;
                    // Empty sections can still own a stale mesh after the last
                    // visible block disappears. Let the provider retire it.
                    boolean empty = chunk.getSection(y - bottom).isEmpty();
                    if (tasks.offer(cursor.set(x << 4, y << 4, z << 4), empty)) {
                        accepted++;
                        lastWork = now;
                        if (--limit == 0 || System.nanoTime() - now >= budget) break;
                    }
                } while (!sweep.done(deep) && sweep.x() == dx && sweep.z() == dz);
            }
            if ((++visited & 7) == 0 && System.nanoTime() - now >= budget) break;
        }
        if (sweep.done(deep)) {
            if (TRACE && accepted != 0)
                SpectralClient.LOG.info("Secondary terrain: submitted {} sections in {} ms", accepted, (System.nanoTime()-start)/1_000_000);
            sweep.rewind();
            nextScan = now + (accepted > 0 ? 20_000_000L : 160_000_000L);
            start = accepted = 0;
        }
    }
}
