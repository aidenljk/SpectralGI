package dev.spectralgi;

import java.util.Properties;

/**
 * Parameters of an offline render (photo, cinema frame, reference). `strict` selects the unbiased reference
 * estimator (no clamp, no approximations; termination by Russian roulette, optionally a fixed sample budget);
 * otherwise consistent options (radiance clamp, merging integrators) may be enabled and are reported as biased.
 */
public final class OfflineSettings {
    enum Integrator { PATH, BRANCHED, BDPT, VCM, PPM, SPPM, MLT }
    enum Denoiser { NONE, OIDN, OPTIX_TEMPORAL }
    enum Devices { GPU, CPU, BOTH }

    Integrator integrator = Integrator.PATH;
    Denoiser denoiser = Denoiser.OIDN;
    Devices devices = Devices.GPU;
    boolean strict = true;              // unbiased reference estimator
    public int samples = 1024;                 // fixed sample budget per pixel (0 = until time / noise)
    int timeLimit = 0;                  // seconds, 0 = none
    float noiseThreshold = 0f;          // relative standard error of the image mean (0 = off)
    int maxDepth = 0;                   // scattering vertices, 0 = unlimited (Russian roulette)
    int rrDepth = 3;
    int lightSamples = 1;
    int bsdfSplits = 1, splitDepth = 0, splitBudget = 8;
    boolean dispersion = true, waterDispersion = false, volumes = true, manifold = false, prebake = true;
    float fogDensity = 0f, fogHeight = 64f, fogFalloff = 8f, fogAnisotropy = .75f, waterTurbidity = .012f;
    float filterRadius = 1.5f, clampRadiance = 0f;
    float mergeRadius = .1f, mergeAlpha = .75f, largeStep = .3f;   // VCM / PPM / SPPM radius, shrink, MLT large steps
    int width = 0, height = 0;          // 0 = the display size at capture time
    int giRange = 8;                    // chunks of scene captured around the camera
    int seed = 1;
    boolean exr = true, png = true;
    int fps = 30;                       // cinema

    static OfflineSettings defaults() { return new OfflineSettings(); }

    public static OfflineSettings photo() { return defaults(); }

    static OfflineSettings cinema() {
        OfflineSettings s = defaults();
        s.denoiser = Denoiser.OPTIX_TEMPORAL; s.samples = 256; s.strict = false;
        return s;
    }

    /** Layout read by NativeBridge.offlineBegin (host.cpp). */
    /** cameraMedium: material word of the medium the camera starts in (0 air). Strict mode never caps bounces. */
    float[] toNative(int cameraMedium) {
        return new float[]{strict ? 0 : maxDepth, rrDepth, lightSamples, integrator == Integrator.BRANCHED ? Math.max(2, bsdfSplits) : bsdfSplits,
                integrator == Integrator.BRANCHED ? Math.max(1, splitDepth) : splitDepth, splitBudget,
                dispersion ? 1 : 0, waterDispersion ? 1 : 0, volumes ? 1 : 0, strict ? 1 : 0,
                fogDensity, fogHeight, fogFalloff, fogAnisotropy, waterTurbidity, filterRadius, strict ? 0 : clampRadiance, seed,
                integrator.ordinal(), mergeRadius, mergeAlpha, largeStep, manifold ? 1 : 0, cameraMedium & 0xFFFF, cameraMedium >>> 16};
    }

    /**
     * Estimator class of the raw output: path tracing, branched path tracing and BDPT are unbiased in the strict mode;
     * VCM, PPM and SPPM (merging with a shrinking radius) and PSSMLT (bootstrap normalisation, start-up bias) are
     * consistent; a radiance clamp makes any of them biased. Denoised outputs are never ground truth.
     */
    String estimatorKey() {
        if (!strict && (clampRadiance > 0 || maxDepth > 0)) return "biased";      // clamp or bounce cap: truncated estimate
        return switch (integrator) {
            case PATH, BRANCHED, BDPT -> strict ? "unbiased" : "unbiased_fast";
            case VCM, PPM, SPPM, MLT -> "consistent";
        };
    }

    String estimator() {
        return switch (estimatorKey()) {
            case "unbiased" -> "unbiased";
            case "unbiased_fast" -> "unbiased (non-strict options)";
            case "consistent" -> "consistent (biased for finite samples)";
            default -> "biased (radiance clamp)";
        };
    }

    Properties save() {
        Properties p = new Properties();
        p.setProperty("integrator", integrator.name()); p.setProperty("denoiser", denoiser.name()); p.setProperty("devices", devices.name());
        p.setProperty("strict", "" + strict); p.setProperty("samples", "" + samples); p.setProperty("timeLimit", "" + timeLimit);
        p.setProperty("noiseThreshold", "" + noiseThreshold); p.setProperty("maxDepth", "" + maxDepth); p.setProperty("rrDepth", "" + rrDepth);
        p.setProperty("lightSamples", "" + lightSamples); p.setProperty("bsdfSplits", "" + bsdfSplits); p.setProperty("splitDepth", "" + splitDepth);
        p.setProperty("splitBudget", "" + splitBudget); p.setProperty("dispersion", "" + dispersion); p.setProperty("waterDispersion", "" + waterDispersion);
        p.setProperty("volumes", "" + volumes); p.setProperty("manifold", "" + manifold); p.setProperty("prebake", "" + prebake);
        p.setProperty("fogDensity", "" + fogDensity); p.setProperty("fogHeight", "" + fogHeight); p.setProperty("fogFalloff", "" + fogFalloff);
        p.setProperty("fogAnisotropy", "" + fogAnisotropy); p.setProperty("waterTurbidity", "" + waterTurbidity);
        p.setProperty("filterRadius", "" + filterRadius); p.setProperty("clampRadiance", "" + clampRadiance);
        p.setProperty("mergeRadius", "" + mergeRadius); p.setProperty("mergeAlpha", "" + mergeAlpha); p.setProperty("largeStep", "" + largeStep);
        p.setProperty("width", "" + width); p.setProperty("height", "" + height); p.setProperty("giRange", "" + giRange);
        p.setProperty("seed", "" + seed); p.setProperty("exr", "" + exr); p.setProperty("png", "" + png); p.setProperty("fps", "" + fps);
        return p;
    }

    public static OfflineSettings load(Properties p) {
        OfflineSettings s = defaults();
        try {
            s.integrator = Integrator.valueOf(p.getProperty("integrator", s.integrator.name()));
            s.denoiser = Denoiser.valueOf(p.getProperty("denoiser", s.denoiser.name()));
            s.devices = Devices.valueOf(p.getProperty("devices", s.devices.name()));
        } catch (IllegalArgumentException ignored) {}
        s.strict = b(p, "strict", s.strict); s.samples = i(p, "samples", s.samples); s.timeLimit = i(p, "timeLimit", s.timeLimit);
        s.noiseThreshold = f(p, "noiseThreshold", s.noiseThreshold); s.maxDepth = i(p, "maxDepth", s.maxDepth); s.rrDepth = i(p, "rrDepth", s.rrDepth);
        s.lightSamples = i(p, "lightSamples", s.lightSamples); s.bsdfSplits = i(p, "bsdfSplits", s.bsdfSplits); s.splitDepth = i(p, "splitDepth", s.splitDepth);
        s.splitBudget = i(p, "splitBudget", s.splitBudget); s.dispersion = b(p, "dispersion", s.dispersion);
        s.waterDispersion = b(p, "waterDispersion", s.waterDispersion); s.volumes = b(p, "volumes", s.volumes);
        s.manifold = b(p, "manifold", s.manifold); s.prebake = b(p, "prebake", s.prebake);
        s.fogDensity = f(p, "fogDensity", s.fogDensity); s.fogHeight = f(p, "fogHeight", s.fogHeight); s.fogFalloff = f(p, "fogFalloff", s.fogFalloff);
        s.fogAnisotropy = f(p, "fogAnisotropy", s.fogAnisotropy); s.waterTurbidity = f(p, "waterTurbidity", s.waterTurbidity);
        s.filterRadius = f(p, "filterRadius", s.filterRadius); s.clampRadiance = f(p, "clampRadiance", s.clampRadiance);
        s.mergeRadius = f(p, "mergeRadius", s.mergeRadius); s.mergeAlpha = f(p, "mergeAlpha", s.mergeAlpha); s.largeStep = f(p, "largeStep", s.largeStep);
        s.width = i(p, "width", s.width); s.height = i(p, "height", s.height); s.giRange = i(p, "giRange", s.giRange);
        s.seed = i(p, "seed", s.seed); s.exr = b(p, "exr", s.exr); s.png = b(p, "png", s.png); s.fps = i(p, "fps", s.fps);
        return s;
    }

    OfflineSettings copy() { return load(save()); }

    private static int i(Properties p, String k, int d) { try { return Integer.parseInt(p.getProperty(k, "" + d).trim()); } catch (NumberFormatException e) { return d; } }
    private static float f(Properties p, String k, float d) { try { return Float.parseFloat(p.getProperty(k, "" + d).trim()); } catch (NumberFormatException e) { return d; } }
    private static boolean b(Properties p, String k, boolean d) { return Boolean.parseBoolean(p.getProperty(k, "" + d).trim()); }
}
