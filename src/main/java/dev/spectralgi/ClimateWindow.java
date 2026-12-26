package dev.spectralgi;

import dev.spectralgi.api.PrecipitationField;
import static dev.spectralgi.api.PrecipitationField.*;

/**
 * A moving window on a stationary world lattice. Cache the overlap when
 * walking across a cell. Keep one short refresh interval for biome edits
 * and chunks that were unavailable on the previous visit.
 */
final class ClimateWindow {
    @FunctionalInterface interface Lookup {
        byte at(int x, int y, int z);
    }

    private static final int STEP = 4;
    private byte[] cells;
    private int left, bottom, back;
    private double originX, originZ;
    private long scanned;
    private byte fallback;
    private PrecipitationField field;
    private boolean snow;

    boolean hasSnow() { return snow; }

    void reset() {
        cells = null;
        field = null;
        snow = false;
    }

    private static int start(int coordinate) {
        // Cell centres are 2 mod 4. Retain at least 26 blocks around
        // the eye for the 20-block visible particle radius.
        return Math.floorDiv(coordinate, 8) * 8 - 26;
    }

    private static int index(int x, int y, int z) {
        return x + SIDE * (z + SIDE * y);
    }

    PrecipitationField sample(long tick, int px, int py, int pz, double ox, double oz, byte local, Lookup source) {
        int x0 = start(px), y0 = start(py), z0 = start(pz);
        boolean reuse = cells != null && tick >= scanned && tick - scanned < 40 && local == fallback;
        if (reuse && x0 == left && y0 == bottom && z0 == back && ox == originX && oz == originZ)
            return field;

        byte[] next = new byte[SIZE];
        snow = false;
        boolean mixed = false;
        for (int z = 0; z < SIDE; z++) for (int x = 0; x < SIDE; x++) for (int y = 0; y < SIDE; y++) {
            int wx = x0 + STEP*x, wy = y0 + STEP*y, wz = z0 + STEP*z;
            int a = (wx-left)/STEP, b = (wy-bottom)/STEP, c = (wz-back)/STEP;
            byte phase = reuse && a >= 0 && a < SIDE && b >= 0 && b < SIDE && c >= 0 && c < SIDE
                    ? cells[index(a,b,c)] : source.at(wx, wy, wz);
            next[index(x,y,z)] = phase;
            snow |= phase == SNOW;
            mixed |= phase != local;
        }
        if (!reuse) scanned = tick;
        fallback = local;
        cells = next;
        left = x0;
        bottom = y0;
        back = z0;
        originX = ox;
        originZ = oz;
        field = mixed ? new PrecipitationField((float)(left-ox), bottom, (float)(back-oz), STEP, cells) : null;
        return field;
    }
}
