package dev.spectralgi;

/** Adjust the internal ray count from measured GPU time, including denoising and interop. */
final class Resolution {
    private final boolean adaptive = Boolean.parseBoolean(System.getProperty("spectralgi.adaptive", "true"));
    private final double budget = Settings.number("budgetMs", 15, 4, 50);
    private final FrameBudget.Timings timings = new FrameBudget.Timings();
    private int ceiling, width;
    private long changed;

    void reset() { width = 0; }  // Next call seeds a fresh window, even if maxWidth didn't change.

    int width(int limit, double gpuMs, boolean reference) {
        // A single dynamic step discards the whole reference exposure. Keep
        // the user's ray limit even if the last interactive frame was slow.
        if (reference) return limit;
        int minimum = Math.min(limit, Math.max(320, Math.round(limit * .55f)));
        return width(limit, minimum, gpuMs);
    }

    /** Width between minimum and limit that keeps the measured GPU time near the budget. */
    int width(int limit, int minimum, double gpuMs) {
        long now = System.nanoTime();
        if (limit != ceiling || width == 0) {
            ceiling = limit;
            return use(limit, now);
        }
        if (!adaptive || !timings.add(gpuMs, budget)) return width;
        if (timings.samples() < 40 || now - changed < 1_300_000_000L) return width;
        double average = timings.average();
        if (timings.over(budget)) {
            int target = (int)(width * Math.max(.77, Math.sqrt(budget / average))) / 32 * 32;
            if (width > minimum) return use(Math.max(minimum, Math.min(width - 32, target)), now);
        } else if (average < budget * .72 && width < limit) {
            return use(Math.min(limit, width + Math.max(32, width / 10 / 32 * 32)), now);
        }
        return width;
    }

    private int use(int value, long now) {
        changed = now;
        timings.reset();
        width = value;
        return width;
    }
}
