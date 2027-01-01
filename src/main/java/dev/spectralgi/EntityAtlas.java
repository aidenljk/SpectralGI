package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

/** Entity texture shelves below the block atlas. All coordinates in storage
 * and the cinema stream are relative to the first entity row. */
final class EntityAtlas {
    record Patch(int x, int y, int w, int h, byte[] rgba) {
        Patch {
            if (x < 0 || y < 0 || w <= 0 || h <= 0 || (long)w * h > Integer.MAX_VALUE / 4
                    || rgba.length != w * h * 4) throw new IllegalArgumentException("Invalid entity patch");
        }
    }

    /** Render-thread GL readback cache. A packed atlas owns its own coordinates
     * and upload bytes, so evicting an old skin here cannot move a current UV. */
    static final class Cache {
        private final LinkedHashMap<String, Patch> data = new LinkedHashMap<>(32, .75f, true);
        private final int budget;
        private int bytes;

        Cache(int budget) { this.budget = budget; }

        Patch get(String id) { return data.get(id); }

        void put(String id, Patch patch) {
            Patch old = data.remove(id);
            if (old != null) bytes -= old.rgba.length;
            if (patch.rgba.length > budget) return;
            while (bytes > budget - patch.rgba.length || data.size() >= 2048)
                bytes -= data.pollFirstEntry().getValue().rgba.length;
            data.put(id, patch);
            bytes += patch.rgba.length;
        }

        void clear() {
            data.clear();
            bytes = 0;
        }
    }

    final int width, top, maxRows;
    int rows;
    private int shelfX, shelfY, shelfH;
    private final HashMap<String, int[]> placed = new HashMap<>();
    final ArrayList<Patch> patches = new ArrayList<>();

    EntityAtlas(int width, int top, int maxRows) {
        if (width <= 0 || top <= 0 || maxRows < 0) throw new IllegalArgumentException("Invalid atlas dimensions");
        this.width = width;
        this.top = top;
        this.maxRows = maxRows;
    }

    // Only live frames may recycle shelves. Never move a recorded UV.
    private HashSet<String> active;
    private boolean full;

    void beginFrame() {
        if (active == null) active = new HashSet<>();
        else active.clear();
        full = false;
    }

    boolean needsRepack() { return full && active != null && active.size() < placed.size(); }

    int[] lookup(String id) {
        int[] at = placed.get(id);
        if (at != null && active != null) active.add(id);
        return at;
    }

    /** A rejected texture leaves the remaining space on the current shelf usable. */
    int[] place(String id, Patch source) {
        int[] at = lookup(id);
        if (at != null) return at;
        int w = source.w(), h = source.h();
        if (w > width || h > maxRows) return null;
        boolean wrap = shelfX > width - w;
        int x = wrap ? 0 : shelfX, y = wrap ? shelfY + shelfH : shelfY;
        if (y > maxRows - h) {
            full = true;
            return null;
        }
        at = new int[]{x, y, w, h};
        shelfX = x + w;
        shelfY = y;
        shelfH = wrap ? h : Math.max(shelfH, h);
        rows = Math.max(rows, y + h);
        placed.put(id, at);
        if (active != null) active.add(id);
        patches.add(new Patch(x, y, w, h, source.rgba()));
        return at;
    }

    // The native renderer and the scene format bound each image to 2^28 texels.
    static int blockRgbaBytes(int w, int h) {
        if (w <= 0 || h <= 0 || w > 32768 || h > 32768 || (long)w*h > (1L << 28))
            throw new IllegalArgumentException("Unsupported block atlas " + w + "x" + h
                    + " (limit 32768 per side, 268435456 texels). Use a positive spectralgi.detailPoolMiB "
                    + "for static square block sprites or reduce pack resolution.");
        return 4*w*h;
    }

    static int availableRows(int w, int h) {
        blockRgbaBytes(w,h);
        return (Math.min(32768, (1 << 28) / w) - h) & ~3;
    }

    static ByteBuffer plane(int w, int h, int rows, int fill) {
        if (rows < 0 || rows > availableRows(w,h)) throw new IllegalArgumentException("Invalid entity row count");
        int stride = Math.multiplyExact(w, 4);
        int size = Math.multiplyExact(stride, Math.addExact(h, rows));
        ByteBuffer out = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        if (fill != 0) for (int at = stride*h; at < size; at += 4) out.putInt(at, fill);
        return out;
    }

    static void apply(ByteBuffer atlas, int width, int top, List<Patch> patches) {
        int stride = Math.multiplyExact(width, 4);
        if (stride <= 0 || top < 0 || top > atlas.limit() / stride)
            throw new IllegalArgumentException("Invalid entity texture layout");
        int rows = atlas.limit() / stride - top;
        for (Patch p : patches) {
            if (p.x() > width - p.w() || p.y() > rows - p.h())
                throw new IllegalArgumentException("Entity texture outside reserved rows");
            for (int y = 0; y < p.h(); ++y)
                atlas.put((top + p.y() + y) * stride + p.x() * 4, p.rgba(), y * p.w() * 4, p.w() * 4);
        }
    }

    /** One per render thread. The JNI transfer ring copies all bytes before returning. */
    static final class Upload {
        private ByteBuffer buffer;

        void send(Patch patch, int top, boolean offline) {
            int size = patch.rgba().length;
            if (buffer == null || buffer.capacity() < size) buffer = ByteBuffer.allocateDirect(size);
            buffer.clear().put(patch.rgba()).flip();
            int row = Math.addExact(top, patch.y());
            if (offline) NativeBridge.offlineAtlasRegion(patch.x(), row, patch.w(), patch.h(), buffer);
            else NativeBridge.atlasRegion(patch.x(), row, patch.w(), patch.h(), buffer);
        }
    }
}
