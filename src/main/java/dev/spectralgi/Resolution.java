package dev.spectralgi;

/** Adjust the internal ray count from measured GPU time, including denoising and interop. */
final class Resolution {
    private final boolean adaptive = Boolean.parseBoolean(System.getProperty("spectralgi.adaptive", "true"));
    private final double budget = Settings.number("budgetMs", 15, 4, 50);
    private int ceiling, width, samples;
    private double average;
    private long changed;

    int width(int limit, double gpuMs) { return width(limit, Math.min(limit, Math.max(320, Math.round(limit * .55f))), gpuMs); }

    /** Width between minimum and limit that keeps the measured GPU time near the budget. */
    int width(int limit, int minimum, double gpuMs) {
        long now = System.nanoTime();
        if (limit != ceiling || width == 0) {
            ceiling = limit;
            return use(limit, now);
        }
        if (!adaptive || !(gpuMs > 0 && gpuMs < 150)) return width;
        ++samples;
        if (samples < 6) return width;
        average = samples == 6 ? gpuMs : average * .94 + gpuMs * .06;
        if (samples < 40 || now - changed < 1_300_000_000L) return width;
        if (average > budget) {
            int target = (int)(width * Math.max(.77, Math.sqrt(budget / average))) / 32 * 32;
            if (width > minimum) return use(Math.max(minimum, Math.min(width - 32, target)), now);
        } else if (average < budget * .72 && width < limit) {
            return use(Math.min(limit, width + Math.max(32, width / 10 / 32 * 32)), now);
        }
        return width;
    }

    private int use(int value, long now) {
        changed = now;
        samples = 0;
        average = 0;
        width = value;
        return width;
    }
}
