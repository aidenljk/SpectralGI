package dev.spectralgi;

import java.nio.FloatBuffer;
import java.util.Arrays;
import static dev.spectralgi.FilmStatistics.measure;

/** A percentile can hide the last idle tile or an overflow in a bright pixel. */
public final class FilmStatisticsTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void close(double value, double expected) {
        check(Math.abs(value - expected) < 1e-12, value + " expected " + expected);
    }

    private static void groups() {
        // Means 1, 3 and per-channel variances of the mean 1, 4.
        // The second moment may count groups instead of individual samples.
        var sum = FloatBuffer.wrap(new float[]{16,16,16,16, 9,9,9,3}).position(5);
        var sq = FloatBuffer.wrap(new float[]{16,16,16,4, 51,51,51,3}).position(7);
        var stats = measure(sum, sq, 2);
        check(stats.complete() && stats.estimatedPixels() == 2 && stats.invalidPixels() == 0, "coverage");
        var m = stats.metrics();
        close(m.relMse(), .5 * (1 / 1.0016 + 4 / 9.0016));
        close(m.mape(), Math.sqrt(2 / Math.PI) * 5 / 6);
        close(m.rmse(), Math.sqrt(2.5) / 2);
        check(m.noise() >= 1 && m.noise() < 1.03, "log histogram");
        check(m.equals(RenderQueue.metrics(sum, sq, 2)), "legacy metric");
        check(sum.position() == 5 && sq.position() == 7, "destructive read");
        try {
            measure(sum, sq, 3);
            throw new AssertionError("short film");
        } catch (IllegalArgumentException expected) {}
    }

    public static void main(String[] args) {
        groups();
        int pixels = 4096;
        var sum = FloatBuffer.allocate(pixels * 4);
        var sq = FloatBuffer.allocate(pixels * 4);
        Arrays.fill(sum.array(), 24);
        Arrays.fill(sq.array(), 24);
        var settings = OfflineSettings.photo();
        settings.samples = 64;
        settings.noiseThreshold = .005f;
        var complete = measure(sum, sq, pixels);
        var job = new RenderQueue.Job();
        for (var m : OfflineSettings.Metric.values()) {
            settings.stopMetric = m;
            check(!complete.reached(15, settings) && complete.reached(16, settings), "minimum passes " + m);
            job.report(complete.metrics());
            close(job.relMse, 0);
            for (int i = 0; i < 7; i++) {
                if (i == 0) sq.put(3, 1);
                if (i == 1) sum.put(3, 0);
                if (i == 2) sq.put(2, Float.POSITIVE_INFINITY);
                if (i == 3) sq.put(3, Float.NaN);
                if (i == 4) sum.put(1, Float.NaN);
                if (i == 5) sum.put(3, Float.POSITIVE_INFINITY);
                if (i == 6) sq.put(0, -1);
                var missing = measure(sum, sq, pixels);
                check(!missing.complete() && !missing.reached(24, settings), "premature " + m + " " + i);
                check(missing.invalidPixels() == (i >= 2 ? 1 : 0), "invalid " + i);
                check(missing.estimatedPixels() == pixels - 1, "coverage " + i);
                job.report(missing.metrics());
                check(job.noise < 0 && job.rmse < 0 && job.relMse < 0 && job.mape < 0, "stale values");
                close(RenderQueue.metrics(sum, sq, pixels).relMse(), 1);
                for (int j = 0; j < 4; j++) { sum.put(j, 24); sq.put(j, 24); }
            }
        }
        sq.put(0, Float.POSITIVE_INFINITY);
        var bad = measure(sum, sq, pixels);
        settings.samples = 0;
        settings.timeLimit = 60;
        check(!bad.reached(24, settings), "bounded time");
        settings.timeLimit = 0;
        try {
            bad.reached(24, settings);
            throw new AssertionError("unbounded invalid output");
        } catch (IllegalStateException expected) {}
        Arrays.fill(sum.array(), 0);
        Arrays.fill(sq.array(), 0);
        check(!measure(sum, sq, pixels).reached(24, settings), "warmup");
        for (int i = 3; i < pixels * 4; i += 4) { sum.put(i, 24); sq.put(i, 24); }
        check(!measure(sum, sq, pixels).complete(), "undefined luminance scale");
        System.out.println("PASS film coverage, weighted grouped moments and four stopping metrics");
    }
}
