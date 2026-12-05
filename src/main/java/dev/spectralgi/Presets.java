package dev.spectralgi;

import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.world.LightType;

/**
 * Real-time picture presets: each one fixes the integrator configuration (path depth, neural radiance cache,
 * photon caustics, dispersion) and the reconstruction size (DLSS mode). CUSTOM keeps whatever was set by hand.
 *
 * ADAPTIVE changes its configuration while playing. Every frame here traces one path per pixel, so the choice is
 * not "more samples or better samples" per pixel but how the frame budget is split between RESOLUTION (DLSS render
 * size: more pixels, i.e. more samples per second and finer detail for the reconstruction) and PATH QUALITY
 * (deeper paths, the radiance cache: less noise and energy in each sample). Which one buys more depends on where the
 * error comes from, so the preset classifies the view from what the game knows at the camera:
 *  - open sky in daylight: direct sunlight dominates and is sampled exactly at the first vertex; deeper paths add
 *    little, the error is detail and sharpness -> keep the DLSS Quality size, spend less on depth (3-6 bounces);
 *  - indoors, caves, night, under water: the light is mostly indirect (or from emitters through several bounces);
 *    the error is noise and missing energy -> deep paths first (5-8 bounces), resolution
 *    is the first thing to give up.
 * A ladder of configurations ordered by cost exists for each class; the controller moves one rung at a time from
 * the measured GPU time (EMA): down when over the budget, up when the next better rung is predicted to fit 85% of
 * it (render cost ~ pixels x (bounces + 2)). DLSS mode changes reset its history, so rungs change at most every 3 s.
 */
final class Presets {
    enum Preset { CUSTOM, PERFORMANCE, BALANCED, QUALITY, CINEMATIC, ADAPTIVE }

    // -Dspectralgi.preset wins; -D overrides of the preset's options (QA, tests) mean Custom; older settings files with
    // hand-set options and no preset keep them (Custom); otherwise Balanced (the old defaults).
    static Preset preset = initial();

    private static Preset initial() {
        String forced = System.getProperty("spectralgi.preset");
        if (forced != null) return parse(forced);
        for (String k : new String[]{"bounces", "flags", "dlssQuality", "neuralCache", "denoiser", "reference"})
            if (System.getProperty("spectralgi." + k) != null) return Preset.CUSTOM;
        boolean handSet = Settings.has("bounces") || Settings.has("flags") || Settings.has("dlssQuality") || Settings.has("neuralCache");
        return parse(Settings.text("preset", handSet ? "CUSTOM" : "BALANCED"));
    }
    private static Preset parse(String s) {
        try { return Preset.valueOf(s.trim()); } catch (IllegalArgumentException e) { return Preset.BALANCED; }
    }

    /** One configuration: DLSS mode (NGX value), bounces, radiance cache, flags (1 GI, 2 caustics, 4 dispersion). */
    record Rung(int dlss, int bounces, boolean cache, int flags) {}
    private static final double[] UPSCALE_OF = {2.0, 1.724, 1.5, 3.0, 1.0, 1.0};   // by NGX value 0..5 (5 = DLAA)

    // best -> cheapest. Neighbouring rungs mostly differ in path depth only (history kept, see host.cpp render()); the
    // DLSS size changes rarely (each change resets the reconstruction's history), Ultra Performance only at the end.
    // The neural radiance cache stays on in every rung (switching it on and off restarted its training each time;
    // measured on: GPU p50 +3-5%, p95 -11..-13%, frame p95 -33..-44%, mean fps +1-3%, same picture).
    private static final Rung[] OPEN = {
            new Rung(2, 6, true, 7), new Rung(2, 5, true, 7), new Rung(2, 4, true, 7), new Rung(2, 3, true, 7),
            new Rung(1, 3, true, 7), new Rung(0, 3, true, 7), new Rung(3, 3, true, 3)};
    private static final Rung[] ENCLOSED = {
            new Rung(2, 12, true, 7), new Rung(2, 8, true, 7), new Rung(1, 8, true, 7), new Rung(1, 6, true, 7),
            new Rung(1, 5, true, 7), new Rung(0, 5, true, 7), new Rung(3, 4, true, 3)};
    private static boolean enclosed;
    private static int rung = 2, samples, pending;
    private static double average;
    private static long changed, classified, modeChanged;
    // measured GPU time per rung (EMA while it runs, with the time it was measured) and rungs that overshot the budget
    private static final double[][] measured = new double[2][7];
    private static final long[][] measuredAt = new long[2][7], blockedUntil = new long[2][7];
    /** Fixed presets: applied once when chosen (and at start). */
    static void apply(Preset p) {
        preset = p;
        Settings.put("preset", p.name());
        switch (p) {
            case PERFORMANCE -> set(-1, 3, true, 1);
            case BALANCED -> set(-1, 5, false, 7);
            case QUALITY -> set(2, 8, false, 7);
            case CINEMATIC -> set(5, 12, true, 7);
            case ADAPTIVE -> { samples = 0; changed = 0; classified = 0; use(current()[rung]); }
            case CUSTOM -> {}
        }
    }

    private static void set(int dlss, int bounces, boolean cache, int flags) {
        SpectralClient.dlssQuality = dlss; SpectralClient.bounces = bounces; SpectralClient.neuralCache = cache;
        SpectralClient.flags = (SpectralClient.flags & ~7) | flags;
        if (SpectralClient.denoiser == 0) SpectralClient.denoiser = 2;
        SpectralClient.reference = false;
    }

    private static void use(Rung r) { set(r.dlss(), r.bounces(), r.cache(), r.flags()); }

    private static Rung[] current() { return enclosed ? ENCLOSED : OPEN; }

    /** A manual change of any option leaves the preset. */
    static void manual() { if (preset != Preset.CUSTOM) { preset = Preset.CUSTOM; Settings.put("preset", preset.name()); } }

    private static double cost(Rung r) { return Math.pow(1.0 / UPSCALE_OF[r.dlss()], 2) * (r.bounces() + 2) * (r.cache() ? .9 : 1); }

    /**
     * Per traced frame (render thread), with the last frame's GPU time in ms. The scene class changes only after three
     * agreeing one-second checks with a hysteresis on the sky light (open from 13, enclosed below 10): the light level
     * at the camera flickered at doorways and every class change reset DLSS. A step up uses the time measured on that
     * rung within the last minute when there is one (the pixel model predicted 12.6 ms for Performance at 5.6 ms in
     * Ultra Performance; it took 16-19 ms, and the preset oscillated); a rung that went over the budget is not tried
     * again for 30 s.
     */
    static void frame(MinecraftClient client, Camera camera, double gpuMs, double budget) {
        if (preset != Preset.ADAPTIVE || client.world == null) return;
        long now = System.nanoTime();
        int cls = enclosed ? 1 : 0;
        if (now - classified > 1_000_000_000L) {
            classified = now;
            int skyLight = client.world.getLightLevel(LightType.SKY, camera.getBlockPos());
            boolean water = camera.getSubmersionType() == CameraSubmersionType.WATER;
            boolean day = client.world.isDay();
            boolean closed = enclosed ? !(skyLight >= 13 && day && !water) : (skyLight < 10 || !day || water);
            pending = closed != enclosed ? pending + 1 : 0;
            if (pending >= 3) {
                pending = 0;
                double c = cost(current()[rung]); int c0 = current()[rung].dlss();
                enclosed = closed;
                Rung[] l = current(); int best = 0;
                for (int i = 1; i < l.length; ++i) if (Math.abs(cost(l[i]) - c) < Math.abs(cost(l[best]) - c)) best = i;
                if (l[best].dlss() != c0) modeChanged = now;
                rung = best; use(l[rung]); changed = now; samples = 0;
                SpectralClient.LOG.info("Adaptive preset: {} (scene class changed)", status(false));
                return;
            }
        }
        if (!(gpuMs > 0 && gpuMs < 200)) return;
        average = samples++ < 8 ? gpuMs : average * .94 + gpuMs * .06;
        if (samples >= 45) { measured[cls][rung] = average; measuredAt[cls][rung] = now; }
        if (samples < 45 || now - changed < 3_000_000_000L) return;
        Rung[] l = current();
        int next = rung;
        if (average > budget && rung < l.length - 1) {
            next = rung + 1;
            blockedUntil[cls][rung] = now + 30_000_000_000L;
        } else if (rung > 0 && now >= blockedUntil[cls][rung - 1]) {
            boolean known = measured[cls][rung - 1] > 0 && now - measuredAt[cls][rung - 1] < 60_000_000_000L;
            double predicted = known ? measured[cls][rung - 1] : average * cost(l[rung - 1]) / cost(l[rung]);
            if (predicted < budget * .85) next = rung - 1;
        }
        // a DLSS size change at most every 10 s (it resets the reconstruction's history); depth changes every 3 s
        if (next != rung && l[next].dlss() != l[rung].dlss() && now - modeChanged < 10_000_000_000L) next = rung;
        if (next != rung) {
            if (l[next].dlss() != l[rung].dlss()) modeChanged = now;
            rung = next; use(l[rung]); changed = now; samples = 0;
            SpectralClient.LOG.info("Adaptive preset: {} (GPU {} ms, budget {} ms)", status(false), String.format("%.1f", average), budget);
        }
    }
    /** Status: for Adaptive the scene class and the rung in use ("" for the other presets); localized for the settings
     *  screen, English for the log. */
    static String status(boolean localized) {
        if (preset != Preset.ADAPTIVE) return "";
        Rung r = current()[rung];
        String[] dlss = {"performance", "balanced", "quality", "ultra_performance", "auto", "dlaa"};
        java.util.function.Function<String, String> t = key -> localized ? Lang.get(key) : Lang.english(key);
        return String.format(t.apply("spectralgi.status.rung"), t.apply(enclosed ? "spectralgi.status.enclosed" : "spectralgi.status.open_sky"),
                t.apply("spectralgi.dlss." + dlss[Math.clamp(r.dlss(), 0, 5)]), r.bounces(), r.cache() ? t.apply("spectralgi.status.cache") : "");
    }
}
