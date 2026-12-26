package dev.spectralgi;

import java.util.HashSet;

/** Exhaustively check resumed terrain scans, including negative offsets and the second pass. */
public final class SectionSweepTest {
    private record Cell(int x, int y, int z) {}

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void exercise(int radius, int height) {
        var sweep = new SectionSweep(radius, height);
        for (boolean full : new boolean[]{false, true, true, false}) {
            var expected = new HashSet<Cell>();
            for (int x = -radius; x <= radius; x++)
                for (int z = -radius; z <= radius; z++)
                    for (int y = -height; y <= height; y++) {
                        int top = x - z;
                        if (Math.floorMod(x + z, 7) == 3) continue;
                        if (full || Math.abs(y) <= 2 || y >= top - 2 || (Math.abs(x) <= 3 && Math.abs(z) <= 3))
                            expected.add(new Cell(x, y, z));
                    }
            int steps = 0, previousRadius = 0, pass = 0;
            while (!sweep.done(full)) {
                int x = sweep.x(), y = sweep.y(), z = sweep.z();
                int distance = Math.max(Math.abs(x), Math.abs(z));
                if (distance < previousRadius) {
                    check(distance == 0 && full && pass++ == 0, "out of order");
                }
                previousRadius = distance;
                if (Math.floorMod(x + z, 7) == 3) sweep.nextColumn();
                else {
                    if (sweep.wants(x - z, full)) {
                        check(expected.remove(new Cell(x, y, z)), "duplicate or out-of-band cell");
                    }
                    sweep.next();
                }
                check(++steps <= 2 * (2*radius+1)*(2*radius+1)*(2*height+1), "scan did not terminate");
            }
            check(expected.isEmpty(), "incomplete sweep");
            sweep.rewind();
            check(sweep.x() == 0 && sweep.z() == 0 && sweep.y() == height, "rewind");
        }
    }

    public static void main(String[] args) {
        for (int r : new int[]{0, 1, 3, 4, 6, 10, 16})
            for (int h : new int[]{0, 1, 3, 8}) exercise(r, h);
        System.out.println("PASS section sweep");
    }
}
