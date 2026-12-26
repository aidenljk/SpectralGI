package dev.spectralgi;

/** Scouting a shot can match millions of voxels. Keep only the first
 * requested positions, in traversal order for equal distances. */
final class BlockSearch {
    static final int SCOUT_LIMIT = 16;
    @FunctionalInterface interface Visitor { void accept(int x, int y, int z); }
    private final int x, y, z;
    private final long limit;
    private final long[] distance;
    private final int[] nearest;
    private int size;
    private long count;

    BlockSearch(int x, int y, int z, int radius) {
        this(x, y, z, radius, SCOUT_LIMIT);
    }

    BlockSearch(int x, int y, int z, int radius, int capacity) {
        if (radius < 0 || capacity < 1) throw new IllegalArgumentException("Invalid block search bounds");
        distance = new long[capacity];
        nearest = new int[3 * capacity];
        this.x = x;
        this.y = y;
        this.z = z;
        limit = square(radius);
    }

    private static long square(long x) { return x * x; }

    private static long gap(int p, int start) {
        return Math.max(0, Math.max(start - p, p - (start + 15)));
    }

    boolean intersects(int a, int b, int c) {
        return intersects(a, b, c, false);
    }

    boolean intersects(int a, int b, int c, boolean nearestOnly) {
        long lower = square(gap(x, a)) + square(gap(y, b)) + square(gap(z, c));
        if (lower > limit) return false;
        return !nearestOnly || size < distance.length || lower < distance[size - 1];
    }

    void visit(int a, int b, int c) {
        long d = square(a - x) + square(b - y) + square(c - z);
        if (d > limit) return;
        count++;
        if (size == distance.length && distance[size - 1] <= d) return;
        int i = Math.min(size, distance.length - 1);
        while (i > 0 && distance[i - 1] > d) i--;
        int move = Math.min(size, distance.length - 1) - i;
        if (move > 0) {
            System.arraycopy(distance, i, distance, i + 1, move);
            System.arraycopy(nearest, 3 * i, nearest, 3 * (i + 1), 3 * move);
        }
        distance[i] = d;
        nearest[3 * i] = a;
        nearest[3 * i + 1] = b;
        nearest[3 * i + 2] = c;
        if (size < distance.length) size++;
    }

    long count() { return count; }

    void forEach(Visitor visitor) {
        for (int i = 0; i < 3 * size; i += 3)
            visitor.accept(nearest[i], nearest[i + 1], nearest[i + 2]);
    }

    String positions() {
        var result = new StringBuilder();
        for (int i = 0; i < 3 * size; i += 3)
            result.append(' ').append(nearest[i]).append(',').append(nearest[i + 1]).append(',').append(nearest[i + 2]);
        return result.toString();
    }
}
