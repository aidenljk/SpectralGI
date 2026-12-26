package dev.spectralgi.api;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Read-only access to client blocks during one environment callback.
 * Reads never request a chunk. Use absolute block coordinates, including
 * for a camera with a nonzero floating origin. The handle expires on return
 * and is confined to the calling thread. Samples can be retained.
 */
public interface FrameBlocks {
    int MAX_RADIUS = 64;
    int MAX_RESULTS = 256;

    /**
     * A copy of the block state, with registry ID, serialized properties
     * and emitted light level (0 to 15). The level is Minecraft luminance,
     * independent of resource pack emission and incident lighting.
     */
    record Sample(int x, int y, int z, String id, Map<String, String> properties, int luminance) {
        public Sample {
            java.util.Objects.requireNonNull(id);
            properties = Map.copyOf(properties);
            if (luminance < 0 || luminance > 15) throw new IllegalArgumentException("Invalid light level");
        }
    }

    /** An empty result means unloaded or outside the world. Loaded air is a regular sample. */
    Optional<Sample> at(int x, int y, int z);

    /**
     * Find a registered block by ID within an inclusive radius of the
     * camera's block. Order by squared distance, breaking ties in section
     * traversal order. An unregistered ID gives an empty list. Use 0 to
     * {@link #MAX_RADIUS} blocks and request 1 to {@link #MAX_RESULTS} hits.
     * Cache results between nearby frames when possible.
     */
    List<Sample> nearest(String id, int radius, int limit);
}
