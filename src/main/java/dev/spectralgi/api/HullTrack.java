package dev.spectralgi.api;

import java.util.Arrays;

/**
 * Moving surface pressure for a small watercraft. Samples are evenly
 * spaced in time, oldest first, in the camera's floating origin. Coordinates
 * are block metres. Age and interval are seconds, strength scales pressure.
 * The renderer interpolates the path and reconstructs up to 2.1 seconds
 * of dispersive wake without retaining rendered frames.
 */
public final class HullTrack {
    public static final int MAX_POINTS = 8;
    public static final float LIFETIME = 2.1f;
    private final float level, age, interval, strength;
    private final float[] xz;

    /** Supply two to eight x,z pairs, an interval of 5 to 300 ms and
     *  strength in (0,3]. Use Environment.clearHull() to remove a track. */
    public HullTrack(float level, float age, float interval, float strength, float... xz) {
        if (xz == null || xz.length % 2 != 0) throw new IllegalArgumentException("Expected x,z pairs");
        check(level, age, interval, strength, xz.length / 2);
        this.level = level;
        this.age = age;
        this.interval = interval;
        this.strength = strength;
        this.xz = xz.clone();
        for (float v : this.xz) coordinate(v);
    }
    public int size() { return xz.length / 2; }
    public float level() { return level; }
    public float age() { return age; }
    public float interval() { return interval; }
    public float strength() { return strength; }
    public float[] positions() { return xz.clone(); }

    private static void coordinate(float v) {
        if (!(Math.abs(v) <= 1.e8f)) throw new IllegalArgumentException("Hull outside world");
    }
    private static void check(float y, float age, float step, float gain, float count) {
        coordinate(y);
        if (!(count >= 2 && count <= MAX_POINTS && count == (int)count &&
                age >= 0 && age <= LIFETIME && step >= .005f && step <= .3f && gain > 0 && gain <= 3))
            throw new IllegalArgumentException("Invalid hull trajectory");
    }

    static void validate(float[] camera, int off, int end) {
        int unused = off + 1;
        if (camera[off] != 0) {
            check(camera[off + 1], camera[off + 2], camera[off + 3], camera[off + 4], camera[off]);
            unused = off + 5 + 2 * (int)camera[off];
            for (int i = off + 5; i < unused; i++) coordinate(camera[i]);
        }
        for (int i = unused; i < end; i++)
            if (camera[i] != 0) throw new IllegalArgumentException("Unsupported environment field " + i);
    }

    static HullTrack read(float[] camera, int off) {
        return new HullTrack(camera[off + 1], camera[off + 2], camera[off + 3], camera[off + 4],
                Arrays.copyOfRange(camera, off + 5, off + 5 + 2 * (int)camera[off]));
    }

    void write(float[] camera, int off) {
        camera[off] = size();
        camera[off + 1] = level;
        camera[off + 2] = age;
        camera[off + 3] = interval;
        camera[off + 4] = strength;
        System.arraycopy(xz, 0, camera, off + 5, xz.length);
    }
}
