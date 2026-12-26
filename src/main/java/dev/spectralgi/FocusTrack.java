package dev.spectralgi;

import dev.spectralgi.api.Lens;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A focus pull is smooth in optical power (1 / distance). A cubic in
 * distance itself would linger at infinity and rush through the foreground.
 * Use shape-preserving Hermite slopes, stopping at holds, turns and ends.
 */
final class FocusTrack {
    private record Key(float time, float metres) {}
    private final List<Key> keys;
    private final double[] slope;

    static FocusTrack load(Path file) throws IOException {
        List<Key> keys = new ArrayList<>();
        if (!Files.exists(file)) return new FocusTrack(keys);
        if (Files.size(file) > 1024 * 1024) throw new IOException("Focus track exceeds 1 MiB");
        try (BufferedReader input = Files.newBufferedReader(file)) {
            String line;
            int n = 0;
            while ((line = input.readLine()) != null) {
                n++;
                line = line.split("#", 2)[0].trim();
                if (line.isEmpty()) continue;
                String[] fields = line.split("\\s+");
                try {
                    if (fields.length != 2) throw new IllegalArgumentException("expected seconds and focus distance");
                    float t = Float.parseFloat(fields[0]), d = Float.parseFloat(fields[1]);
                    if (!(t >= 0 && Float.isFinite(t)) || (!keys.isEmpty() && t <= keys.getLast().time))
                        throw new IllegalArgumentException("expected increasing, finite, non-negative times");
                    Lens.PINHOLE.focusAt(d); // use the same domain as photo, cinema and extensions
                    keys.add(new Key(t, d));
                } catch (IllegalArgumentException e) {
                    throw new IOException(file + " line " + n + " " + e.getMessage(), e);
                }
            }
        }
        return new FocusTrack(keys);
    }

    private FocusTrack(List<Key> keys) {
        this.keys = keys;
        slope = new double[keys.size()];
        for (int i = 1; i + 1 < keys.size(); ++i) {
            Key a = keys.get(i-1), b = keys.get(i), c = keys.get(i+1);
            double l = b.time - a.time, r = c.time - b.time;
            double x = (1. / b.metres - 1. / a.metres) / l, y = (1. / c.metres - 1. / b.metres) / r;
            if (x * y > 0) slope[i] = 3 * (l + r) / ((2 * r + l) / x + (2 * l + r) / y);
        }
    }

    boolean active() { return !keys.isEmpty(); }
    float duration() { return active() ? keys.getLast().time : 0; }

    float distance(float time) {
        if (time <= keys.getFirst().time) return keys.getFirst().metres;
        if (time >= duration()) return keys.getLast().metres;
        int lo = 0, hi = keys.size() - 1;
        while (hi - lo > 1) {
            int mid = (lo + hi) >>> 1;
            if (time >= keys.get(mid).time) lo = mid;
            else hi = mid;
        }
        Key a = keys.get(lo), b = keys.get(hi);
        double h = b.time - a.time, u = (time - a.time) / h, v = 1 - u;
        double power = v * v * (1 + 2*u) / a.metres + u * u * (1 + 2*v) / b.metres
                + h * u * v * (v * slope[lo] - u * slope[hi]);
        return (float)(1 / power);
    }
}
