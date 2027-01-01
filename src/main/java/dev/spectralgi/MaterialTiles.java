package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * Lossless block-atlas construction. A 16 x 16 page is the size of an ordinary vanilla sprite.
 * The palette holds immutable RGBA words in 1 MiB slabs. Only the page table is writable.
 * Partial pages use read/modify/write so arbitrary sprite dimensions and atlas alignments work.
 * The pack and the generated material pass share this builder, including zero-cost holes.
 */
final class MaterialTiles implements AutoCloseable {
    private static final int SIDE = 16, WORDS = SIDE*SIDE, PER_SLAB = 1024;
    static final int SLAB_BYTES = PER_SLAB * WORDS * Integer.BYTES;
    private final int w, h, columns;
    private final int[] table, tile = new int[WORDS];
    private final IntFunction<ByteBuffer> allocate;
    private final Consumer<ByteBuffer> free;
    private final ArrayList<ByteBuffer> buffers = new ArrayList<>();
    private final ArrayList<IntBuffer> data = new ArrayList<>();
    private int[] buckets = new int[1024];  // page + 1, zero means empty
    private int pages;

    MaterialTiles(int w, int h, int fill, IntFunction<ByteBuffer> allocate, Consumer<ByteBuffer> free) {
        if (w <= 0 || h <= 0 || w > 32768 || h > 32768 || (long)w*h > (1L<<28))
            throw new IllegalArgumentException("Invalid material atlas");
        this.w = w;
        this.h = h;
        columns = (w+15)/16;
        this.allocate = allocate;
        this.free = free;
        table = new int[columns*((h+15)/16)];
        Arrays.fill(tile, fill);
        intern(); // The untouched area is page zero.
    }

    int[] directory() { return table; }
    ByteBuffer[] slabs() { return buffers.toArray(ByteBuffer[]::new); }
    int pageCount() { return pages; }

    private static int hash(int[] pixels) {
        int x = Arrays.hashCode(pixels);
        x = (x ^ x >>> 16) * 0x7feb352d;
        x = (x ^ x >>> 15) * 0x846ca68b;
        return x ^ x >>> 16;
    }

    private static int offset(int id) { return id % PER_SLAB * WORDS; }
    private IntBuffer slab(int id) { return data.get(id/PER_SLAB); }

    private void grow() {
        int[] old = buckets, copy = new int[WORDS];
        buckets = new int[Math.multiplyExact(2, old.length)];
        for (int entry : old) if (entry != 0) {
            slab(entry-1).get(offset(entry-1), copy);
            int at = hash(copy) & (buckets.length-1);
            while (buckets[at] != 0) at = (at + 1) & (buckets.length-1);
            buckets[at] = entry;
        }
    }

    private boolean matches(int id) {
        IntBuffer words = slab(id);
        int start = offset(id);
        for (int i = 0; i < WORDS; ++i) if (words.get(start+i) != tile[i]) return false;
        return true;
    }

    private int intern() {
        if (pages >= buckets.length * 3 / 4) grow();
        int at = hash(tile) & (buckets.length-1);
        while (buckets[at] != 0) {
            if (matches(buckets[at]-1)) return buckets[at]-1;
            at = (at + 1) & (buckets.length-1);
        }
        if (pages%PER_SLAB == 0) {
            ByteBuffer buf = allocate.apply(SLAB_BYTES);
            buffers.add(buf);
            data.add(buf.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer());
        }
        slab(pages).put(offset(pages), tile);
        buckets[at] = pages + 1;
        return pages++;
    }

    void put(int x, int y, int width, int height, IntBuffer pixels) {
        transfer(x,y,width,height,pixels,true);
    }

    void get(int x, int y, int width, int height, IntBuffer pixels) {
        transfer(x,y,width,height,pixels,false);
    }

    private void transfer(int x, int y, int width, int height, IntBuffer pixels, boolean write) {
        if (pages == 0) throw new IllegalStateException("Material atlas closed");
        if (width <= 0 || height <= 0 || x < 0 || y < 0 || x > w-width || y > h-height
                || pixels.limit() < width*height) throw new IllegalArgumentException("Invalid material rectangle");
        for (int py = y&-16; py < y+height; py += SIDE) for (int px = x&-16; px < x+width; px += SIDE) {
            int index = py/16*columns + px/16;
            int l = Math.max(px,x), r = Math.min(px+16,x+width);
            int t = Math.max(py,y), b = Math.min(py+16,y+height);
            int id = table[index];
            if (!write || r-l != 16 || b-t != 16) slab(id).get(offset(id), tile);
            for (int j = t; j < b; ++j) {
                int line = (j-py)*16+l-px, dest = (j-y)*width+l-x;
                if (write) pixels.get(dest, tile, line, r-l);
                else pixels.put(dest, tile, line, r-l);
            }
            if (write) table[index] = intern();
        }
    }

    @Override public void close() {
        pages = 0;
        data.clear();
        buffers.forEach(free);
        buffers.clear();
    }
}
