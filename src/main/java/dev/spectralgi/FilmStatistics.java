package dev.spectralgi;

import dev.spectralgi.RenderQueue.Metrics;
import java.nio.FloatBuffer;

/** Coverage and error of the raw signed camera film. Missing estimates
 * cannot certify a target error even when a percentile would ignore them.
 * A full black image has no relative scale. In both cases metrics is null. */
public record FilmStatistics(Metrics metrics, int estimatedPixels, int invalidPixels) {
    public boolean complete() { return metrics != null; }

    // The old four-number API has no coverage field. Preserve its
    // sentinel for films which do not yet have an error estimate.
    Metrics orDefault() { return complete() ? metrics : new Metrics(1, 1, 1, 1); }

    boolean reached(int pass, OfflineSettings settings) {
        if (!(settings.noiseThreshold > 0) || pass < 16) return false;
        if (invalidPixels != 0 && settings.samples <= 0 && settings.timeLimit <= 0)
            throw new IllegalStateException("Non-finite or invalid film moments at " + invalidPixels
                    + " pixels prevent error-only stopping");
        return complete() && metrics.of(settings.stopMetric) <= settings.noiseThreshold;
    }

    /** Read RGBA sums and second moments from index zero, preserving the
     * buffer positions. A is the film weight or the moment count. These
     * can differ, for example with grouped Markov chains. */
    public static FilmStatistics measure(FloatBuffer sum, FloatBuffer sq, int pixels) {
        if (pixels <= 0 || pixels > Math.min(sum.limit(), sq.limit()) / 4)
            throw new IllegalArgumentException("Expected two RGBA films with " + pixels + " pixels");
        final double[] weight = {.2126, .7152, .0722};
        double average = 0;
        int counted = 0, invalid = 0;
        for (int i = 0; i < pixels; ++i) {
            int p = 4 * i;
            float c = sum.get(p + 3), n = sq.get(p + 3);
            if (!Float.isFinite(c) || !Float.isFinite(n) || c < 0 || n < 0) {
                ++invalid;
                continue;
            }
            if (c == 0 || n < 2) continue;
            double y = 0;
            boolean valid = true;
            for (int ch = 0; ch < 3; ++ch) {
                y += weight[ch] * sum.get(p + ch) / c;
                float q = sq.get(p + ch);
                if (!(q >= 0) || !Float.isFinite(q)) valid = false;
            }
            if (!valid || !Double.isFinite(y)) ++invalid;
            else { average += y; ++counted; }
        }
        if (counted != pixels || !(average > 0))
            return new FilmStatistics(null, counted, invalid);
        average /= counted;
        final double floor = .02 * average;
        final int bins = 512;
        int[] histogram = new int[bins];
        double relSum = 0, apeSum = 0, varSum = 0;
        for (int i = 0; i < pixels; ++i) {
            int p = 4 * i;
            double n = sq.get(p + 3), c = sum.get(p + 3);
            double var = 0, y = 0;
            for (int ch = 0; ch < 3; ++ch) {
                double m = sum.get(p + ch) / c;
                var += weight[ch] * Math.max(0, sq.get(p + ch) / n - m * m) / (n - 1);
                y += weight[ch] * m;
            }
            double rel = Math.sqrt(var) / Math.max(Math.abs(y), floor);
            int b = (int)Math.floor((Math.log10(Math.max(rel, 1e-5)) + 5) / 6 * bins);
            histogram[Math.clamp(b, 0, bins - 1)]++;
            relSum += var / (y * y + floor * floor);
            apeSum += Math.sqrt(2 / Math.PI) * rel;
            varSum += var;
        }
        double noise = Math.max(percentile(histogram, pixels, .95), .25 * percentile(histogram, pixels, .995));
        var values = new Metrics(noise, relSum / pixels, apeSum / pixels, Math.sqrt(varSum / pixels) / average);
        return new FilmStatistics(values, pixels, 0);
    }

    // Upper bound of the log-spaced bin, from 1e-5 to 10.
    private static double percentile(int[] histogram, int total, double q) {
        int acc = 0, target = (int)Math.ceil(q * total);
        for (int b = 0; b < histogram.length; ++b) {
            acc += histogram[b];
            if (acc >= target) return Math.pow(10, (b + 1) * 6.0 / histogram.length - 5);
        }
        return 10;
    }
}
