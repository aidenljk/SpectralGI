package dev.spectralgi;

/** Centre-out enumeration of a section box. Pass one covers the eye and the surface. */
final class SectionSweep {
    private final int[] columns;
    final int horizontal, vertical;
    private int column, layer, pass;

    SectionSweep(int radius, int height) {
        horizontal = radius;
        vertical = height;
        columns = new int[(2*radius+1)*(2*radius+1)];
        int i = 0;
        for (int r = 0; r <= radius; r++)
            for (int z = -r; z <= r; z++)
                for (int x = -r; x <= r; x++)
                    if (Math.max(Math.abs(x), Math.abs(z)) == r)
                        columns[i++] = (x << 16) | (z & 65535);
    }

    int x() { return columns[column] >> 16; }
    int z() { return (short)columns[column]; }
    int y() { return vertical - layer; }

    boolean wants(int relativeTop, boolean includeDepth) {
        // Near the player, also catch shafts, underground emitters and
        // floors below a pool. Visit the other strata after this pass.
        boolean priority = Math.abs(y()) <= 2 || y() >= relativeTop - 2 ||
                Math.max(Math.abs(x()), Math.abs(z())) <= 3;
        return pass == 0 ? priority : includeDepth && !priority;
    }

    void next() {
        if (++layer > 2*vertical) nextColumn();
    }
    void nextColumn() {
        layer = 0;
        if (++column == columns.length) { column = 0; pass++; }
    }
    boolean done(boolean includeDepth) { return pass > (includeDepth ? 1 : 0); }
    void rewind() { column = layer = pass = 0; }
}
