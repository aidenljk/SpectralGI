package dev.spectralgi.api;

import java.util.Arrays;
import java.util.List;

import static dev.spectralgi.api.Environment.FLOATS;

/** Host-only camera tail, before the optional graphics program. Version
 * minus one is a presence mask. Bits 0..4 keep the layouts of v1..32.
 * All lengths refer to scalar floats. The last bank list is delimited
 * by the record length, so earlier arrays must declare their own size. */
final class WeatherLayout {
    static final int TAG = -73912, VERSION = 1, EXTRA = 32, FIELD = FLOATS + EXTRA;
    static final int REGION = 1, LAYER = 2, VOLUMES = 4, SNOW = 8, BUBBLES = 16, LUNAR_SIZE = 32;
    static final int MAX_END = FIELD + PrecipitationField.FLOATS + HeightFog.FLOATS + SnowCoating.FLOATS
            + 1 + BubbleField.MAX_FLOATS + FogVolume.FLOATS * FogVolume.LIMIT;
    static final int DARK_ADAPTATION = 64, DAYLIGHT_BALANCE = 128; // look only, no extra floats
    private static final int MASK = REGION | LAYER | VOLUMES | SNOW | BUBBLES | LUNAR_SIZE |
            DARK_ADAPTATION | DAYLIGHT_BALANCE;

    private WeatherLayout() {}

    static boolean recorded(float[] camera, int flag) {
        return camera.length >= FIELD && camera[FLOATS] == TAG &&
                (((int)camera[FLOATS + 1] - VERSION) & flag) != 0;
    }

    static int layer(float[] camera) {
        return FIELD + (recorded(camera, REGION) ? PrecipitationField.FLOATS : 0);
    }

    static int coating(float[] camera) {
        return layer(camera) + (recorded(camera, LAYER) ? HeightFog.FLOATS : 0);
    }

    private static int disc(float[] camera) {
        return coating(camera) + (recorded(camera, SNOW) ? SnowCoating.FLOATS : 0);
    }

    static float diameter(float[] camera) {
        return recorded(camera, LUNAR_SIZE) ? camera[disc(camera)] : 0;
    }

    static int bubbles(float[] camera) {
        return disc(camera) + (recorded(camera, LUNAR_SIZE) ? 1 : 0);
    }

    static int banks(float[] camera) {
        int at = bubbles(camera);
        return recorded(camera, BUBBLES) ? BubbleField.end(camera, at) : at;
    }

    static int validate(float[] camera) {
        if (camera.length < FIELD) throw new IllegalArgumentException("Incomplete environment extension");
        float version = camera[FLOATS + 1], size = camera[FLOATS + 2];
        if (!(version >= VERSION && version <= VERSION + MASK && version == (int)version &&
                size >= EXTRA && size <= MAX_END - FLOATS && size == (int)size))
            throw new IllegalArgumentException("Invalid environment extension");
        int end = FLOATS + (int)size;
        int start = bubbles(camera);
        if (end > camera.length || start > end) throw new IllegalArgumentException("Incomplete weather record");
        if (recorded(camera, LUNAR_SIZE)) checkDiameter(diameter(camera));
        if (recorded(camera, BUBBLES)) start = BubbleField.validate(camera, start, end);
        int tail = end - start;
        if (recorded(camera, VOLUMES) ? tail <= 0 || tail > FogVolume.LIMIT * FogVolume.FLOATS ||
                tail % FogVolume.FLOATS != 0 : tail != 0)
            throw new IllegalArgumentException("Invalid weather record length");
        if (recorded(camera, REGION)) PrecipitationField.validate(camera, FIELD);
        if (recorded(camera, LAYER) && HeightFog.read(camera, layer(camera)).extinction() == 0)
            throw new IllegalArgumentException("Empty height fog extension");
        if (recorded(camera, SNOW) && SnowCoating.read(camera, coating(camera)).waterEquivalent() == 0)
            throw new IllegalArgumentException("Empty snow coating");
        for (int i = start; i < end; i += FogVolume.FLOATS) FogVolume.read(camera, i);
        return end;
    }

    static void checkDiameter(float diameter) {
        if (!(diameter >= .1f && diameter <= Environment.MAX_MOON_DIAMETER))
            throw new IllegalArgumentException("Expected a lunar diameter of 0.1 to 6.5 degrees");
    }

    static float[] replace(float[] v, boolean local, HeightFog fog, SnowCoating snow, float diameter,
                           BubbleField air, List<FogVolume> banks) {
        int old = FLOATS + (int)v[FLOATS + 2];
        int start = FIELD + (local ? PrecipitationField.FLOATS : 0);
        int coating = start + (fog != null ? HeightFog.FLOATS : 0);
        int disc = coating + (snow != null ? SnowCoating.FLOATS : 0);
        int bubbles = disc + (diameter > 0 ? 1 : 0);
        int volumes = bubbles + (air.active() ? BubbleField.HEADER + air.volumes().size() * FogVolume.FLOATS : 0);
        int end = volumes + banks.size() * FogVolume.FLOATS;
        if (end != old) {
            float[] out = Arrays.copyOf(v, end + v.length - old);
            System.arraycopy(v, old, out, end, v.length - old);
            v = out;
        }
        v[FLOATS + 1] = VERSION + ((local ? REGION : 0) | (fog != null ? LAYER : 0)
                | (recorded(v, DARK_ADAPTATION) ? DARK_ADAPTATION : 0)
                | (recorded(v, DAYLIGHT_BALANCE) ? DAYLIGHT_BALANCE : 0)
                | (snow != null ? SNOW : 0) | (diameter > 0 ? LUNAR_SIZE : 0)
                | (air.active() ? BUBBLES : 0) | (banks.isEmpty() ? 0 : VOLUMES));
        v[FLOATS + 2] = end - FLOATS;
        if (fog != null) fog.store(v, start);
        if (snow != null) snow.store(v, coating);
        if (diameter > 0) v[disc] = diameter;
        if (air.active()) air.store(v, bubbles);
        FogVolume.storeList(v, volumes, banks);
        return v;
    }
}
