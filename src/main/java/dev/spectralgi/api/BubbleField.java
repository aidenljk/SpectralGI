package dev.spectralgi.api;

import java.util.List;

/**
 * Air entrained in liquid water. The two gains scale emission below
 * waterfall impacts and behind a recorded moving hull respectively.
 * Independent authored clouds use the same coordinates, radius and
 * peak extinction per block as {@link FogVolume}. Only their submerged
 * portions scatter, with the phase function of air bubbles in water.
 */
public record BubbleField(float falls, float wake, List<FogVolume> volumes) {
    public static final BubbleField NONE = new BubbleField(0, 0, List.of());
    static final int HEADER = 3;
    static final int MAX_FLOATS = HEADER + FogVolume.FLOATS * FogVolume.LIMIT;

    public BubbleField {
        checkGains(falls, wake);
        volumes = List.copyOf(volumes);
        if (volumes.size() > FogVolume.LIMIT) throw new IllegalArgumentException("Too many bubble volumes");
    }

    public BubbleField(float falls, float wake) {
        this(falls, wake, List.of());
    }

    /** Parse the two automatic sources. Accept "falls,wake", one
     * strength for both, or "off". Authored clouds are set separately. */
    public static BubbleField parse(String text) {
        if ("off".equalsIgnoreCase(text)) return NONE;
        String[] v = text.split(",", -1);
        if (v.length > 2) throw new IllegalArgumentException("Expected bubble strengths falls,wake");
        float falls = Float.parseFloat(v[0]);
        return new BubbleField(falls, v.length == 2 ? Float.parseFloat(v[1]) : falls);
    }

    /** Replace the authored clouds and preserve both automatic gains. */
    public BubbleField withVolumes(List<FogVolume> clouds) {
        return new BubbleField(falls, wake, clouds);
    }

    private static void checkGains(float falls, float wake) {
        if (!(falls >= 0 && falls <= 4 && wake >= 0 && wake <= 4))
            throw new IllegalArgumentException("Bubble strengths must be in [0,4]");
    }

    public boolean active() {
        return falls > 0 || wake > 0 || !volumes.isEmpty();
    }

    /** Check the count before offset arithmetic, even when a graphics
     * program follows the declared environment. */
    static int validate(float[] v, int at, int end) {
        if (end - at < HEADER) throw new IllegalArgumentException("Incomplete bubble header");
        checkGains(v[at], v[at + 1]);
        float count = v[at + 2];
        if (!(count >= 0 && count <= FogVolume.LIMIT && count == (int)count &&
                (count > 0 || v[at] > 0 || v[at + 1] > 0)))
            throw new IllegalArgumentException("Invalid bubble volume count");
        int next = at + HEADER + (int)count * FogVolume.FLOATS;
        if (next > end) throw new IllegalArgumentException("Incomplete bubble field");
        for (int i = at + HEADER; i < next; i += FogVolume.FLOATS) FogVolume.read(v, i);
        return next;
    }

    static int end(float[] v, int at) {
        return at + HEADER + (int)v[at + 2] * FogVolume.FLOATS;
    }

    static BubbleField read(float[] v, int at) {
        return new BubbleField(v[at], v[at + 1], FogVolume.readList(v, at + HEADER, end(v, at)));
    }

    void store(float[] v, int at) {
        v[at] = falls;
        v[at + 1] = wake;
        v[at + 2] = volumes.size();
        FogVolume.storeList(v, at + HEADER, volumes);
    }
}
