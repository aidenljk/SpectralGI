package dev.spectralgi;

/** GPU controller for the adaptive picture preset. The caller supplies monotonic nanoseconds. */
final class FrameBudget {
    private static final long SECOND = 1_000_000_000L;
    private final double[][] measured;
    private final long[][] measuredAt, blockedUntil;
    private int samples, slow;
    private double average;
    private long changed, resized;
    FrameBudget(int levels) {
        measured = new double[2][levels];
        measuredAt = new long[2][levels];
        blockedUntil = new long[2][levels];
    }

    void reset(long now, boolean resize) {
        changed = now;
        if (resize) resized = now;
        average = 0;
        samples = slow = 0;
    }
    double average() { return average; }

    int choose(int cls, int rung, double ms, double budget, double upCost,
               boolean upResizes, boolean downResizes, long now) {
        if (!(ms > 0) || !Double.isFinite(ms)) return rung;
        // Ignore history setup, then seed the EMA with a mean. A single upload stall
        // cannot trigger the fast path, even if it was the first measured frame.
        if (++samples <= 6) return rung;
        double bounded = Math.min(ms, 3 * budget);
        average += (bounded - average) / Math.min(samples - 6, 16);
        slow = ms > 1.35 * budget ? slow + 1 : 0;
        boolean urgent = slow >= 12 && now - changed >= SECOND / 2;
        boolean mature = samples >= 45 && now - changed >= 3 * SECOND;
        if (!mature && !urgent) return rung;
        measured[cls][rung] = average;
        measuredAt[cls][rung] = now;
        // A prolonged budget miss gets a shorter cooldown. Improving quality
        // still requires a stable estimate and a full ten seconds after resize.
        if (rung + 1 < measured[cls].length && (urgent || average > budget)) {
            if (downResizes && now - resized < (urgent ? 2 : 10) * SECOND) return rung;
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