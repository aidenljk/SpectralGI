package dev.spectralgi;

import dev.spectralgi.api.FrameBlocks;
import dev.spectralgi.api.SpectralExtension;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

/** One provider's short-lived view. No game object crosses the extension boundary. */
final class LoadedBlocks implements FrameBlocks, AutoCloseable {
    private ClientWorld world;
    private Thread owner;
    private final SpectralExtension.Frame frame;

    LoadedBlocks(ClientWorld world, SpectralExtension.Frame frame) {
        this.world = world;
        this.frame = frame;
        owner = Thread.currentThread();
    }

    @Override public void close() {
        owner = null;
        world = null;
    }

    private void requireActive() {
        if (Thread.currentThread() != owner)
            throw new IllegalStateException("Use the block view only on the thread and within the callback that received it");
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
        return property.name(state.get(property));
    }

    private static Map<String,String> properties(BlockState state) {
        if (state.getProperties().isEmpty()) return Map.of();
        var result = new HashMap<String,String>();
        for (var p : state.getProperties()) result.put(p.getName(), value(state, p));
        return Map.copyOf(result);
    }

    @Override public Optional<Sample> at(int x, int y, int z) {
        requireActive();
        if (y < world.getBottomY() || y >= world.getTopY()) return Optional.empty();
        var chunk = world.getChunkManager().getWorldChunk(x >> 4, z >> 4, false);
        if (chunk == null) return Optional.empty();
        var state = chunk.getBlockState(new BlockPos(x, y, z));
        return Optional.of(new Sample(x, y, z, Registries.BLOCK.getId(state.getBlock()).toString(),
                properties(state), state.getLuminance()));
    }

    @Override public List<Sample> nearest(String name, int radius, int limit) {
        requireActive();
        if (radius < 0 || radius > MAX_RADIUS || limit < 1 || limit > MAX_RESULTS)
            throw new IllegalArgumentException("Invalid block search radius or limit");
        var id = Identifier.of(name);
        if (!Registries.BLOCK.containsId(id)) return List.of();
        var centre = BlockPos.ofFloored(frame.x(), frame.y(), frame.z());
        var hits = search(world, centre, Registries.BLOCK.get(id), radius, radius, limit, true);
        if (hits.count() == 0) return List.of();
        var samples = new ArrayList<Sample>();
        hits.forEach((x, y, z) -> at(x, y, z).ifPresent(samples::add));
        return List.copyOf(samples);
    }

    // The film scout reports the total as well as the nearest positions.
    // An extension needs only the latter and can reject distant sections
    // once its list fills. Keep the same tie order for both callers.
    static BlockSearch search(ClientWorld world, BlockPos centre, Block block, int radius,
                              int range, int limit, boolean nearestOnly) {
        int x0 = centre.getX(), z0 = centre.getZ();
        var hits = new BlockSearch(x0, centre.getY(), z0, radius, limit);
        for (int cx = (x0-range) >> 4; cx <= (x0+range) >> 4; ++cx)
            for (int cz = (z0-range) >> 4; cz <= (z0+range) >> 4; ++cz) {
                var chunk = world.getChunkManager().getWorldChunk(cx, cz, false);
                if (chunk == null) continue;
                var sections = chunk.getSectionArray();
                for (int i = 0; i < sections.length; ++i) {
                    int base = chunk.sectionIndexToCoord(i) << 4;
                    var section = sections[i];
                    if (section == null || !hits.intersects(cx << 4, base, cz << 4, nearestOnly)
                            || !section.hasAny(state -> state.isOf(block))) continue;
                    for (int y = 0; y < 16; ++y) for (int z = 0; z < 16; ++z) for (int x = 0; x < 16; ++x)
                        if (section.getBlockState(x, y, z).isOf(block))
                            hits.visit((cx << 4) + x, base + y, (cz << 4) + z);
                }
            }
        return hits;
    }
}
