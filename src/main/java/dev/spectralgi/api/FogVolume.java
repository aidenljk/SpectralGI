package dev.spectralgi.api;

import java.util.ArrayList;
import java.util.List;

/**
 * A compact density profile. Used for fine droplets in air or, when
 * supplied to {@link BubbleField}, for bubbles in liquid water.
 * Coordinates are in blocks relative to the
 * scene origin on X and Z, with absolute world Y. Radii are semi-axes. At
 * normalized distance r from the centre, extinction per block is
 * extinction * max(0, 1 - r²)². Densities add wherever volumes overlap.
 * A diameter along X has optical depth 16 * radiusX * extinction / 15.
 */
public record FogVolume(float x, float y, float z, float radiusX, float radiusY, float radiusZ, float extinction) {
    public static final int LIMIT = 128;
    static final int FLOATS = 7;

    public FogVolume {
        if (!(Math.abs(x) <= 1e8f && Math.abs(z) <= 1e8f && Math.abs(y) <= 1e6f &&
                axis(radiusX) && axis(radiusY) && axis(radiusZ) && extinction >= 0 && extinction <= 10))
            throw new IllegalArgumentException("Invalid fog volume centre, radii or extinction");
    }

    private static boolean axis(float r) { return r >= .01f && r <= 4096; }

    /** Parse world-space centres before subtracting the floating origin.
     * Separate volumes with |. Use off to remove all authored volumes. */
    public static List<FogVolume> parse(String specification, double originX, double originZ) {
        if ("off".equalsIgnoreCase(specification)) return List.of();
        String[] groups = specification.split("\\|", LIMIT + 1);
        if (groups.length > LIMIT) throw new IllegalArgumentException("Too many fog volumes");
        var result = new ArrayList<FogVolume>(groups.length);
        for (String group : groups) {
            String[] p = group.split(",", FLOATS + 1);
            if (p.length != FLOATS) throw new IllegalArgumentException("Expected x,y,z,radiusX,radiusY,radiusZ,extinction");
            result.add(new FogVolume((float)(Double.parseDouble(p[0]) - originX), Float.parseFloat(p[1]),
                    (float)(Double.parseDouble(p[2]) - originZ), Float.parseFloat(p[3]), Float.parseFloat(p[4]),
                    Float.parseFloat(p[5]), Float.parseFloat(p[6])));
        }
        return List.copyOf(result);
    }

    static FogVolume read(float[] v, int at) {
        return new FogVolume(v[at], v[at + 1], v[at + 2], v[at + 3], v[at + 4], v[at + 5], v[at + 6]);
    }

    void store(float[] v, int at) {
        v[at] = x;
        v[at + 1] = y;
        v[at + 2] = z;
        v[at + 3] = radiusX;
        v[at + 4] = radiusY;
        v[at + 5] = radiusZ;
        v[at + 6] = extinction;
    }

    static List<FogVolume> readList(float[] v, int start, int end) {
        var volumes = new ArrayList<FogVolume>((end - start) / FLOATS);
        for (int i = start; i < end; i += FLOATS) volumes.add(read(v, i));
        return List.copyOf(volumes);
    }

    static void storeList(float[] v, int start, List<FogVolume> volumes) {
        for (FogVolume volume : volumes) {
            volume.store(v, start);
            start += FLOATS;
        }
    }

    FogVolume translated(float dx, float dz) {
        return new FogVolume(x + dx, y, z + dz, radiusX, radiusY, radiusZ, extinction);
    }
}
