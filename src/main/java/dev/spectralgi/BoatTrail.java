package dev.spectralgi;

import dev.spectralgi.api.HullTrack;

/**
 * Keeps the last 42 ticks of one hull in world doubles. The game can
 * render several frames per tick or miss ticks. Only the resampled
 * pressure path crosses the API and gets written to a snapshot.
 */
final class BoatTrail {
    private static final int HISTORY = 42, CAPACITY = HISTORY + 2;
    private final double[] x = new double[CAPACITY], z = new double[CAPACITY];
    private int entity;
    private long first, end;
    private double level;
    private boolean active;

    void reset() { active = false; }

    boolean follows(int id, long tick) {
        return active && id == entity && tick >= end - 1 && tick - end <= 3;
    }

    // Minecraft's prev/current pair describes [tick, tick + 1]. A skipped
    // draw is a gap between samples, not an acceleration or a new impact.
    void record(int id, long tick, double px, double pz, double u, double v, double water) {
        if (!Double.isFinite(px + pz + u + v + water) || Math.hypot(px-u, pz-v) > .6) {
            if (entity == id) reset();
            return;
        }
        if (!follows(id, tick) || tick < end || Math.abs(level-water) > .62 ||
                Math.hypot(px-x[slot(end)], pz-z[slot(end)]) > .6 * (tick-end) + .1) {
            first = end = tick;
            entity = id;
            active = true;
        }
        if (tick > end) {
            double a = x[slot(end)], b = z[slot(end)];
            for (long i = end + 1; i < tick; i++) {
                double t = (double)(i-end)/(tick-end);
                put(i, a+t*(px-a), b+t*(pz-b));
            }
        }
        put(tick, px, pz);
        put(tick+1, u, v);
        level = water;
        end = tick+1;
        first = Math.max(first, end-HISTORY-1);
    }

    private static int slot(long tick) { return Math.floorMod(tick, CAPACITY); }
    private void put(long tick, double u, double v) {
        x[slot(tick)] = u;
        z[slot(tick)] = v;
    }
    private double sample(double[] axis, double t) {
        long i = (long)Math.floor(t);
        if (i >= end) return axis[slot(end)];
        double u = axis[slot(i)];
        return u + (t-i)*(axis[slot(i+1)]-u);
    }

    HullTrack at(long tick, float delta, double ox, double oz) {
        if (!active || tick < first) return null;
        double now = tick + (double)Math.clamp(delta, 0, 1);
        double last = Math.min(end, now);
        float age = (float)((now-last)*.05);
        if (age >= HullTrack.LIFETIME) {
            reset();
            return null;
        }
        double span = Math.min(HISTORY, last-first);
        if (span < .1) return null;
        int count = Math.min(HullTrack.MAX_POINTS, 1+(int)Math.floor(span*10));
        double step = span/(count-1);
        float[] xz = new float[2*count];
        double distance = 0;
        for (int i = 0; i < count; i++) {
            double t = Math.max(first, last-(count-1-i)*step);
            xz[2*i] = (float)(sample(x,t)-ox);
            xz[2*i+1] = (float)(sample(z,t)-oz);
            if (i > 0) distance += Math.abs(xz[2*i]-xz[2*i-2]) + Math.abs(xz[2*i+1]-xz[2*i-1]);
        }
        if (distance < .001) return null;
        return new HullTrack((float)level, age, (float)(step*.05), 1, xz);
    }
}
