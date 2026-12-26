package dev.spectralgi.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A seekable weather track for recorded or generated shots. Output time and
 * simulation time are independent. The wind velocity interpolates linearly,
 * so the integrated offset can be computed directly even after a cut or seek.
 *
 * <p>Use {@link #parse(String, float[])} once for the initial environment.
 * Then sample {@link #apply(double, float[])} in any order. A track has no
 * game dependency and retains neither an input camera nor a graphics program.
 */
public final class WeatherTrack {
    private record Key(double[] row, double x, double z) {}
    // The first four columns also determine displacement, so every
    // active track supplies them. The other groups can be independent.
    private enum Channel {
        WEATHER(4,5), SUN(9,4), FOG(13,4), SNOW(17,2), BUBBLES(19,2), NIGHT(21,2);
        final int start, size;
        Channel(int start, int size) { this.start = start; this.size = size; }
    }

    private record Layout(List<Channel> channels, int width, int extent) {
        static Layout positional(int width) {
            var channels = new ArrayList<Channel>();
            int count = 4;
            for (Channel c : Channel.values()) {
                if (count >= width) break;
                channels.add(c);
                count += c.size;
            }
            if (count != width)
                throw new IllegalArgumentException("expected 4, 9, 13, 17, 19, 21 or 23 columns");
            return new Layout(List.copyOf(channels), width, width);
        }

        static Layout named(String[] names) {
            if (names.length < 2) throw new IllegalArgumentException("missing channel name");
            var channels = new ArrayList<Channel>();
            int width = 4, extent = 4;
            for (int i = 1; i < names.length; ++i) {
                Channel c;
                try { c = Channel.valueOf(names[i].toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException e) { throw new IllegalArgumentException("unknown channel " + names[i]); }
                if (channels.contains(c)) throw new IllegalArgumentException("duplicate channel " + names[i]);
                channels.add(c);
                width += c.size;
                extent = Math.max(extent, c.start + c.size);
            }
            return new Layout(List.copyOf(channels), width, extent);
        }

        private static double number(String text) {
            double value = Double.parseDouble(text);
            if (!Double.isFinite(value)) throw new IllegalArgumentException("nonfinite key");
            return value;
        }

        double[] read(String[] fields) {
            if (fields.length != width) throw new IllegalArgumentException("expected " + width + " columns");
            double[] v = new double[extent];
            for (int i = 0; i < 4; ++i) v[i] = number(fields[i]);
            int at = 4;
            for (Channel c : channels) {
                for (int i = c.start; i < c.start + c.size; ++i) {
                    v[i] = number(fields[at++]);
                    if (c == Channel.WEATHER || c == Channel.SUN || c == Channel.NIGHT) {
                        if (i == 9) continue;
                        double lo = i == 10 ? -90 : i == 7 ? -1 : 0;
                        double hi = i == 10 ? 90 : c == Channel.NIGHT ? 8 : 1;
                        if (v[i] < lo || v[i] > hi)
                            throw new IllegalArgumentException("column " + at + " outside [" + lo + ", " + hi + "]");
                    }
                }
                switch (c) {
                    case FOG -> layer(v);
                    case SNOW -> snow(v);
                    case BUBBLES -> bubbles(v);
                    default -> { }
                }
            }
            return v;
        }
    }

    private final List<Channel> channels;
    private final List<Key> keys;
    private final double start;
    private final float heading;
    private final String source;

    private WeatherTrack(List<Key> keys, List<Channel> channels, double start, float heading, String source) {
        this.source = source;
        this.keys = List.copyOf(keys);
        this.channels = channels;
        this.start = start;
        this.heading = heading;
    }

    /**
     * Whitespace-separated rows with # comments. Use the same columns throughout.
     * <ul>
     * <li>4 columns: shot seconds, elapsed simulation seconds, wind X and Z (blocks/s).
     * Both clocks start at zero. Shot times increase. Elapsed time may hold.</li>
     * <li>9 columns: append cloud cover, regional rain, thunder, local precipitation
     * (negative for snow) and wetness. Keep the recorded feature switches.</li>
     * <li>13 columns: append solar azimuth (+X toward +Z) and elevation in degrees,
     * daylight and moon strengths. Azimuth is unwrapped for continuous turns.</li>
     * <li>17 columns: append height fog extinction, base Y, scale height
     * and anisotropy. Use zero extinction to clear a captured layer.</li>
     * <li>19 columns: append surface snow in mm water equivalent and
     * optical radius in micrometres. Zero mass removes the layer. Total
     * ice surface area interpolates linearly between keyframes.</li>
     * <li>21 columns: append the submerged bubble gains below waterfalls
     * and in boat wakes, each from 0 to 4. Keep authored clouds.</li>
     * <li>23 columns: append star and aurora strength, both from 0 to 8.</li>
     * </ul>
     * Alternatively, put {@code channels sun night} on the first non-comment
     * line. After the four mandatory clock and wind fields, supply only the
     * named groups, in header order. Available groups are {@code weather},
     * {@code sun}, {@code fog}, {@code snow}, {@code bubbles} and {@code night}.
     * The initial camera anchors displacement and the simulation clock. An empty
     * track preserves every frame, including short legacy cameras.
     */
    public static WeatherTrack parse(String text, float[] initial) {
        var base = Environment.from(initial);
        double x = base.cloudDisplacementX(), z = base.cloudDisplacementZ();
        List<Key> keys = new ArrayList<>();
        double[] last = null;
        Layout layout = null;
        int line = 0;
        var it = (text.startsWith("\ufeff") ? text.substring(1) : text).lines().iterator();
        while (it.hasNext()) {
            ++line;
            String input = it.next().split("#", 2)[0].strip();
            if (input.isEmpty()) continue;
            String[] fields = input.split("\\s+");
            try {
                if (fields[0].equals("channels")) {
                    if (layout != null) throw new IllegalArgumentException("put a single header before all keys");
                    layout = Layout.named(fields);
                    continue;
                }
                if (layout == null) layout = Layout.positional(fields.length);
                double[] v = layout.read(fields);
                if (last == null) {
                    if (v[0] != 0 || v[1] != 0) throw new IllegalArgumentException("both clocks must start at 0");
                } else {
                    if (v[0] <= last[0] || v[1] < last[1])
                        throw new IllegalArgumentException("shot times must increase and simulation must not rewind");
                    double dt = v[1] - last[1];
                    x += .5 * (last[2] + v[2]) * dt;
                    z += .5 * (last[3] + v[3]) * dt;
                }
                if (Math.hypot(v[2], v[3]) > 28) throw new IllegalArgumentException("wind speed exceeds 28 m/s");
                if (!(Math.abs(x) <= 1e10 && Math.abs(z) <= 1e10))
                    throw new IllegalArgumentException("wind displacement outside range");
                keys.add(new Key(v, x, z));
                last = v;
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("weather track line " + line + " " + e.getMessage(), e);
            }
        }
        if (layout != null && keys.isEmpty())
            throw new IllegalArgumentException("weather track line " + line + " missing keys after header");
        float[] c = base.snapshot();
        return new WeatherTrack(keys, layout == null ? List.of() : layout.channels, Math.max(0, c[18]), c[36], text);
    }

    private static BubbleField bubbles(double[] v) {
        return new BubbleField((float)v[19], (float)v[20]);
    }

    private static SnowCoating snow(double[] v) {
        return new SnowCoating((float)v[17], (float)v[18]);
    }

    private static HeightFog layer(double[] v) {
        return new HeightFog((float)v[13], (float)v[14], (float)v[15], (float)v[16]);
    }

    /** Read a UTF-8 track (up to 1 MiB), with filename and line diagnostics. */
    public static WeatherTrack load(Path path, float[] initial) throws IOException {
        if (Files.size(path) > 1024 * 1024) throw new IOException("Weather track exceeds 1 MiB " + path);
        try { return parse(Files.readString(path), initial); }
        catch (IllegalArgumentException e) { throw new IOException(path + " " + e.getMessage(), e); }
    }

    public String source() { return source; }
    public boolean active() { return !keys.isEmpty(); }
    public double duration() { return active() ? keys.getLast().row[0] : 0; }

    private int interval(double seconds) {
        if (!Double.isFinite(seconds)) throw new IllegalArgumentException("Nonfinite shot time");
        int lo = 0, hi = keys.size();
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (keys.get(mid).row[0] <= seconds) lo = mid;
            else hi = mid;
        }
        return lo;
    }

    private static double fraction(double seconds, double[] a, double[] b) {
        return a == b ? 0 : Math.clamp((seconds - a[0]) / (b[0] - a[0]), 0, 1);
    }

    /** Unwrapped elapsed simulation time from the first key. Useful for
     * shutter integration across a day boundary. A hold has zero slope.
     * An empty track leaves the clock under the recording's control. */
    public double elapsed(double seconds) {
        int i = interval(seconds);
        if (!active()) throw new IllegalStateException("No weather clock");
        double[] a = keys.get(i).row, b = keys.get(Math.min(i + 1, keys.size() - 1)).row;
        double u = fraction(seconds, a, b);
        return (1 - u) * a[1] + u * b[1];
    }

    /** Sample a copy of a recorded frame. Unspecified fields, events and pack stages survive. */
    public float[] apply(double seconds, float[] frame) {
        int lo = interval(seconds);
        if (!active()) return frame.clone();
        Key from = keys.get(lo);
        double[] a = from.row, b = keys.get(Math.min(lo + 1, keys.size() - 1)).row;
        double u = fraction(seconds, a, b);
        double[] v = new double[a.length];
        for (int i = 1; i < v.length; ++i) v[i] = (1 - u) * a[i] + u * b[i];
        double dt = v[1] - a[1];
        double x = from.x + .5 * (a[2] + v[2]) * dt;
        double z = from.z + .5 * (a[3] + v[3]) * dt;
        double speed = Math.hypot(v[2], v[3]);
        float direction = speed > 0 ? (float)Math.atan2(v[3], v[2]) : heading;
        var env = Environment.from(frame).wind(direction, (float)speed).cloudDisplacement(x, z);
        if (channels.contains(Channel.FOG)) env.heightFog(layer(v));
        if (channels.contains(Channel.SNOW)) env.snowCoating(SnowCoating.interpolate(snow(a), snow(b), u));
        if (channels.contains(Channel.BUBBLES)) env.bubbles(bubbles(v).withVolumes(env.bubbles().volumes()));
        if (channels.contains(Channel.NIGHT)) env.night((float)v[21], (float)v[22]);
        if (channels.contains(Channel.SUN)) {
            double phi = Math.toRadians(v[9] % 360), el = Math.toRadians(v[10]);
            env.sun((float)(Math.cos(phi) * Math.cos(el)), (float)Math.sin(el),
                    (float)(Math.sin(phi) * Math.cos(el)), (float)v[11], (float)v[12]);
        }
        if (channels.contains(Channel.WEATHER)) {
            float flash = frame.length > 34 ? frame[34] : 0;
            // A precipitation key explicitly directs rain, snow or a dry
            // foreground. A wind-only key keeps the captured biomes.
            env.precipitationField(null).rain((float)v[5]).weather((float)v[7], (float)v[6], flash, (float)v[8]);
        }
        float[] result = env.snapshot();
        result[18] = (float)((start + v[1] % 86400.) % 86400.);
        if (channels.contains(Channel.WEATHER)) result[40] = (float)v[4];
        return result;
    }
}
