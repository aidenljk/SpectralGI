import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.TerrainCodec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * Local colours for command replays. Look up a tint by section, owner cell
 * and atlas tile, never by the geometry of the face being compared. A
 * different model in the same location still uses its own sprite and UV.
 * Only inspect a section if a replay actually needs a tinted block there.
 */
final class CapturedTints {
    private static final int WATER = -1;
    private final Map<Long, SceneSnapshot.Section> sources = new HashMap<>();
    private final Map<Long, Map<Long, Integer>> sections = new HashMap<>();
    private final int width, height;

    CapturedTints(SceneSnapshot scene) {
        width = scene.atlasW;
        height = scene.atlasUvRows > 0 ? scene.atlasUvRows : scene.atlasH;
        for (var s : scene.sections)
            sources.put(Voxel.key(s.x(), s.y(), s.z()), s);
    }

    int sample(int x, int y, int z, int[] sprite, int fallback) {
        long chunk = Voxel.key(x >> 4, y >> 4, z >> 4);
        var samples = sections.computeIfAbsent(chunk, this::index);
        int cell = (x & 15) | (y & 15) << 4 | (z & 15) << 8;
        int tile = sprite == null ? WATER : tile(sprite[0], sprite[1]);
        return samples.getOrDefault(key(cell, tile), fallback);
    }

    private int tile(int x, int y) { return (y >> 4) * width + (x >> 4); }
    private static long key(int cell, int tile) { return (long)tile << 12 | cell; }

    private Map<Long, Integer> index(long chunk) {
        var s = sources.get(chunk);
        if (s == null) return Map.of();
        Map<Long, Integer> samples = new HashMap<>();
        ByteBuffer b = s.quads().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int q = 0; q < s.count(); ++q) {
            int at = q * TerrainCodec.QUAD_BYTES;
            int material = b.getInt(at + 96), kind = material & 255;
            int tint = Integer.reverseBytes(b.getInt(at + 20)) >>> 8;
            if (kind != 3 && (tint == 0xffffff || kind != 0 && kind != 4)) continue;
            int cell = TerrainCodec.ownerCell(b, at);
            if (cell < 0) continue;
            if (kind == 3) {
                if ((material >>> 8) != 0) samples.putIfAbsent(key(cell, WATER), material >>> 8);
                continue;
            }
            float u = 0, v = 0;
            for (int i = at; i < at + 96; i += 24) {
                u += b.getFloat(i + 12);
                v += b.getFloat(i + 16);
            }
            int tile = tile((int)(u * .25f * width), (int)(v * .25f * height));
            samples.putIfAbsent(key(cell, tile), tint);
        }
        return samples;
    }
}
