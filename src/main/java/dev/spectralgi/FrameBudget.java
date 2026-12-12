package dev.spectralgi;

/** GPU controller for the adaptive picture preset. The caller supplies monotonic nanoseconds. */
final class FrameBudget {
    private static final long SECOND = 1_000_000_000L;
    private final double[][] measured;
    private final long[][] measuredAt, blockedUntil;
    private final Timings timings = new Timings();
    private int slow;
    private long changed, resized;
    FrameBudget(int levels) {
        measured = new double[2][levels];
        measuredAt = new long[2][levels];
        blockedUntil = new long[2][levels];
    }

    void reset(long now, boolean resize) {
        changed = now;
        if (resize) resized = now;
        timings.reset();
        slow = 0;
    }
    double average() { return timings.average; }

    // Keep sustained overload visible while limiting one slow frame's influence on quality.
    static double timingSample(double ms, double budget) {
        return ms > 0 && Double.isFinite(ms) ? Math.min(ms, 3 * budget) : 0;
    }

    /** Same timing rules for the preset, automatic DLSS and native resolution scaling. */
    static final class Timings {
        private int samples, misses;
        private double average;

        void reset() { samples = misses = 0; average = 0; }
        int samples() { return samples; }
        double average() { return average; }

        boolean add(double ms, double budget) {
            double bounded = timingSample(ms, budget);
            if (bounded == 0 || ++samples <= 6) return false;
            average += (bounded - average) / Math.min(samples - 6, 16);
            // A single upload stall can move a near-budget EMA across the threshold
            // for many frames. Count actual misses in the last 32 valid timings.
            misses = (misses << 1) | (bounded > budget ? 1 : 0);
            return true;
        }

        boolean over(double budget) { return average > budget && Integer.bitCount(misses) >= 4; }
        boolean sustained(double budget) { return average > 1.08 * budget && Integer.bitCount(misses) >= 24; }
    }

    int choose(int cls, int rung, double ms, double budget, double upCost,
               boolean upResizes, boolean downResizes, long now) {
        if (!timings.add(ms, budget)) return rung;
        double average = timings.average;
        slow = ms > 1.35 * budget ? slow + 1 : 0;
        boolean urgent = slow >= 12 && now - changed >= SECOND / 2;
        boolean mature = timings.samples >= 45 && now - changed >= 3 * SECOND;
        if (!mature && !urgent) return rung;
        measured[cls][rung] = average;
        measuredAt[cls][rung] = now;
        // A prolonged budget miss gets a shorter cooldown. Improving quality
        // still requires a stable estimate and a full ten seconds after resize.
        if (rung + 1 < measured[cls].length && (urgent || timings.over(budget))) {
            int cooldown = urgent ? 2 : timings.sustained(budget) ? 3 : 10;
            if (downResizes && now - resized < cooldown * SECOND) return rung;
            blockedUntil[cls][rung] = now + 30 * SECOND;
            return rung + 1;
        }
        if (!mature || rung == 0 || now < blockedUntil[cls][rung-1] ||
            (upResizes && now - resized < 10 * SECOND)) return rung;
        boolean known = measured[cls][rung-1] > 0 && now - measuredAt[cls][rung-1] < 60 * SECOND;
        double predicted = known ? measured[cls][rung-1] : average * upCost;
        // Stale timings from another view must never upgrade a GPU already at its budget.
        return Math.max(average, predicted) < budget * .85 ? rung - 1 : rung;
    }
}
