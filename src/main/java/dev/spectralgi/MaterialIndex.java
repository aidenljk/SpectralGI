package dev.spectralgi;

import java.util.Arrays;

/** Sprite ownership for captured UVs. Most atlas tiles are inside one sprite.
 * Only a boundary crossing the interior of a tile needs individual words.
 * The whole material word is payload, including its sign bit. */
final class MaterialIndex {
    private static final int SHIFT = 4, SIDE = 1 << SHIFT, MASK = SIDE - 1;
    private final int width, height, columns;
    private final int[] tiles;
    private int[][] edges;

    MaterialIndex(int width, int height) {
        if (width < 1 || height < 1 || width > 32768 || height > 32768)
            throw new IllegalArgumentException("Invalid atlas size");
        this.width = width;
        this.height = height;
        columns = (width + MASK) >> SHIFT;
        tiles = new int[columns * ((height + MASK) >> SHIFT)];
    }

    void fill(int x, int y, int endX, int endY, int material) {
        if (x < 0 || y < 0 || x > endX || y > endY || endX > width || endY > height)
            throw new IllegalArgumentException("Sprite outside atlas");
        if (x == endX || y == endY) return;
        for (int top = y & ~MASK; top < endY; top += SIDE) {
            int row = (top >> SHIFT) * columns;
            for (int left = x & ~MASK; left < endX; left += SIDE) {
                int tile = row + (left >> SHIFT);
                if (left >= x && top >= y && Math.min(width, left+SIDE) <= endX && Math.min(height, top+SIDE) <= endY) {
                    tiles[tile] = material;
                    if (edges != null) edges[tile] = null;
                    continue;
                }
                if (edges == null) edges = new int[tiles.length][];
                int[] words = edges[tile];
                if (words == null) {
                    if (tiles[tile] == material) continue;
                    words = edges[tile] = new int[SIDE * SIDE];
                    if (tiles[tile] != 0) Arrays.fill(words, tiles[tile]);
                }
                int start = Math.max(0, x - left), stop = Math.min(SIDE, endX - left);
                for (int py = Math.max(y, top); py < Math.min(endY, top + SIDE); ++py) {
                    int offset = (py - top) * SIDE;
                    Arrays.fill(words, offset + start, offset + stop, material);
                }
            }
        }
    }

    int at(float u, float v) {
        int x = Math.clamp((int)(u * width), 0, width - 1);
        int y = Math.clamp((int)(v * height), 0, height - 1);
        int tile = (y >> SHIFT) * columns + (x >> SHIFT);
        int[] edge = edges == null ? null : edges[tile];
        return edge == null ? tiles[tile] : edge[((y & MASK) << SHIFT) + (x & MASK)];
    }
}
