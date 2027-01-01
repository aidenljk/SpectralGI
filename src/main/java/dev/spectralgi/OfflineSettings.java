package dev.spectralgi;

import dev.spectralgi.api.Lens;
import dev.spectralgi.api.Shutter;
import dev.spectralgi.api.RayScene;
import java.util.Properties;

/**
 * Parameters of an offline render (photo, cinema frame, reference). `strict` selects the unbiased reference
 * estimator (no clamp, no approximations; termination by Russian roulette, optionally a fixed sample budget);
 * otherwise consistent options (radiance clamp, merging integrators) may be enabled and are reported as biased.
 */
public final class OfflineSettings {
    /** Manual integrators; their ordinals are the native ids (Adaptive is native id 7, see toNative). */
    enum Integrator { PATH, BRANCHED, BDPT, VCM, PPM, SPPM, MLT }
    static final int ADAPTIVE_ID = 7;
    enum Denoiser { NONE, OIDN, OPTIX_TEMPORAL }
    enum Devices { GPU, CPU, BOTH }
    /** Stop criterion of the error threshold (all estimated from the estimator's own variance, RenderQueue.metrics):
     *  NOISE p95 relative standard error, RELMSE mean relative MSE, MAPE mean absolute percentage error, RMSE root mean
     *  square error relative to the image mean. Thresholds per metric: thresholds(). */
    enum Metric { NOISE, RELMSE, MAPE, RMSE }

    /** Integrator mode: Adaptive (guided, picks PT / BPT / VCM by measured efficiency) or a manual integrator. */
    boolean adaptive = true;
    /** Adaptive estimator: true = consistent (VCM merging allowed: every caustic), false = unbiased only (PT, BPT). */
    boolean adaptiveMerging = true;
    /** Use guided camera paths for water views in budgeted Adaptive jobs. */
    public boolean adaptiveWater = true;
    /** Reuse the visibility survey for daylight views through foliage in budgeted jobs. */
    public boolean adaptiveCanopy = true;
    /** Tests only (property adaptiveForce): 2 all tiles path traced (with caustic merging), 3 all BPT-style, 4 all VCM,
     *  5 all path traced without caustic merging; 0 = adaptive. */
    int adaptiveForce = 0;
    Integrator integrator = Integrator.PATH;
    // A local integrator extension overrides the native choices without changing
    // them, so switching back restores the user's previous estimator.
    String provider = "";
    boolean external() { return !provider.isEmpty(); }
    Denoiser denoiser = Denoiser.OIDN;
    // Defaults screen only. A queued job has one definite denoiser.
    Denoiser movieDenoiser = Denoiser.OPTIX_TEMPORAL;
    Devices devices = Devices.GPU;
    boolean strict = true;              // unbiased reference estimator
    public int samples = 1024;                 // fixed sample budget per pixel (0 = until time / noise)
    int timeLimit = 0;                  // seconds, 0 = none
    float noiseThreshold = 0f;          // threshold of stopMetric (0 = off); the name is kept for old job files
    Metric stopMetric = Metric.NOISE;
    static float[] thresholds(Metric m) {
        return switch (m) {
            case NOISE -> new float[]{0f, .1f, .05f, .02f, .01f, .005f};
            case RELMSE -> new float[]{0f, 1e-2f, 3e-3f, 1e-3f, 3e-4f, 1e-4f, 3e-5f};
            case MAPE -> new float[]{0f, .05f, .02f, .01f, .005f, .002f};
            case RMSE -> new float[]{0f, .05f, .02f, .01f, .005f, .002f};
        };
    }
    int maxDepth = 0;                   // scattering vertices, 0 = unlimited (Russian roulette)
    int rrDepth = 3;
    int lightSamples = 1;
    int bsdfSplits = 1, splitDepth = 0, splitBudget = 8;
    boolean dispersion = true, waterDispersion = false, volumes = true, manifold = false, prebake = true;
    float fogDensity = 0f, fogHeight = 64f, fogFalloff = 8f, fogAnisotropy = .75f, waterTurbidity = .012f;
    float filterRadius = 1.5f, clampRadiance = 0f;
    float mergeRadius = .1f, mergeAlpha = .75f, largeStep = .3f;   // VCM / PPM / SPPM radius, shrink, MLT large steps
    /** Choices of the merging radius shrink alpha (r_i^2 ~ i^(alpha-1) on surfaces, r_i ~ i^((alpha-1)/3) in volumes):
     *  4/7 is the asymptotically optimal rate for volume merging (MSE ~ N^(-4/7): r ~ i^(-1/7)), 2/3 for surfaces. */
    static final float[] MERGE_ALPHAS = {.5f, 4f / 7f, 2f / 3f, .75f, .9f};
    int width = 0, height = 0;          // 0 = the display size at capture time
    int giRange = 8;                    // chunks of scene captured around the camera
    int seed = 1;
    public Lens lens = Lens.PINHOLE;
    boolean exr = true, png = true, colorExr = true; // Extra nonnegative RGB plane for still photos only.
    boolean cinemaColorExr; // A second float sequence can be large. Opt in independently.
    // Display of the PNGs (never the EXRs, which stay physical radiance), always at the capture's exposure: look = with
    // the light look of the real-time display (bloom of strong light, night look of weak light; Look), off (default) =
    // plain pixels.
    boolean look = false;
    /** Shader pack post-processing of the PNGs -> <name>-post.png: "" none, PACK_REALTIME the pack active in real time
     *  (when one is), else the name of a pack in <game>/shaderpacks (folder or zip). */
    String shaderPack = PACK_REALTIME;
    static final String PACK_REALTIME = "*";
    int fps = 30;                       // cinema
    public Shutter shutter = Shutter.INSTANT;
    public boolean interpolate;

    static OfflineSettings defaults() { return new OfflineSettings(); }

    public static OfflineSettings photo() { return defaults(); }

    static OfflineSettings cinema() {
        OfflineSettings s = defaults();
        s.denoiser = Denoiser.OPTIX_TEMPORAL; s.samples = 256; s.strict = false;
        return s;
    }

    /**
     * Builds a fresh argument block for {@link NativeBridge#offlineBegin} in this version.
     * Persist settings through properties, as the native layout may change between releases.
     * @param cameraMedium packed material word from the scene, or zero for air
     */
    public float[] toNative(int cameraMedium) { return toNative(cameraMedium, lens.focus()); }

    float[] toNative(int cameraMedium, float previousFocus) {
        float[] path = pathSettings(cameraMedium);
        if (!lens.enabled()) return path;
        float[] out = java.util.Arrays.copyOf(path, 34);
        out[27] = lens.focus();
        out[28] = lens.fNumber();
        out[29] = lens.sensorWidth();
        out[30] = lens.blades();
        out[31] = lens.bladeAngle();
        out[32] = lens.squeeze();
        out[33] = previousFocus;
        return out;
    }

    /** Budget of one queue frame or shutter stratum. Add this only after weather and
     * lens parameters. Direct API callers keep the unbudgeted calibration sequence. */
    float[] withBudget(float[] path) {
        if (!adaptive || (timeLimit <= 0 && samples <= 0)) return path;
        boolean water = adaptiveWater && adaptiveForce == 0;
        boolean canopy = adaptiveCanopy && adaptiveForce == 0;
        float[] out = java.util.Arrays.copyOf(path, canopy ? 40 : water ? 39 : 38);
        out[36] = Math.max(0, timeLimit);
        out[37] = Math.max(0, samples);
        if (water) out[38] = 1;
        if (canopy) out[39] = 1;
        return out;
    }

    RayScene.Options rayOptions() {
        return new RayScene.Options(dispersion, waterDispersion, volumes, fogDensity,
                fogHeight, fogFalloff, fogAnisotropy, waterTurbidity);
    }

    private float[] pathSettings(int cameraMedium) {
        // Adaptive runs its own configuration: plain light sampling, no branching, no manifold sampling, no clamp,
        // no bounce cap (its path-tracing candidate is the guided unbiased tracer).
        if (adaptive)
            return new float[]{0, rrDepth, 1, 1, 0, splitBudget, dispersion ? 1 : 0, waterDispersion ? 1 : 0, volumes ? 1 : 0, 1,
                    fogDensity, fogHeight, fogFalloff, fogAnisotropy, waterTurbidity, filterRadius, 0, seed,
                    ADAPTIVE_ID, mergeRadius, mergeAlpha, largeStep, 0, cameraMedium & 0xFFFF, cameraMedium >>> 16,
                    adaptiveMode(), devices == Devices.CPU ? 1 : 0};
        return new float[]{strict ? 0 : maxDepth, rrDepth, lightSamples, integrator == Integrator.BRANCHED ? Math.max(2, bsdfSplits) : bsdfSplits,
                integrator == Integrator.BRANCHED ? Math.max(1, splitDepth) : splitDepth, splitBudget,
                dispersion ? 1 : 0, waterDispersion ? 1 : 0, volumes ? 1 : 0, strict ? 1 : 0,
                fogDensity, fogHeight, fogFalloff, fogAnisotropy, waterTurbidity, filterRadius, strict ? 0 : clampRadiance, seed,
                integrator.ordinal(), mergeRadius, mergeAlpha, largeStep, manifold ? 1 : 0, cameraMedium & 0xFFFF, cameraMedium >>> 16, 0, devices == Devices.CPU ? 1 : 0};
    }

    private int adaptiveMode() {
        return adaptiveForce >= 2 && adaptiveForce <= 5 ? adaptiveForce : adaptiveMerging ? 1 : 0;
    }

    // Adaptive requests strict native paths regardless of the manual preset.
    // In automatic connection-only mode, keep samples disjoint from draws
    // used to train the inherited proposal. Forced modes start cold.
    // CPU-only Adaptive runs the ordinary unguided path tracer.
    boolean freshCinemaStreams() {
        return !external() && devices != Devices.CPU && adaptive && adaptiveMode() == 0;
    }

    boolean usesAdaptiveMerging() {
        int mode = adaptiveMode();
        return mode == 1 || mode == 2 || mode == 4;
    }

    /**
     * Estimator class of the raw output: path tracing, branched path tracing and BDPT are unbiased in the strict mode;
     * VCM, PPM and SPPM (merging with a shrinking radius) and PSSMLT (bootstrap normalisation, start-up bias) are
     * consistent; a radiance clamp makes any of them biased. Denoised outputs are never ground truth.
     */
    String estimatorKey() {
        if (external()) return "external";
        if (adaptive) return usesAdaptiveMerging() ? "consistent" : "unbiased";
        if (!strict && (clampRadiance > 0 || maxDepth > 0)) return "biased";      // clamp or bounce cap: truncated estimate
        return switch (integrator) {
            case PATH, BRANCHED, BDPT -> strict ? "unbiased" : "unbiased_fast";
            case VCM, PPM, SPPM, MLT -> "consistent";
        };
    }

    /** Readable class; "unbiased" is relative to the scene model (see the manifest's model and subsampled lines). */
    String estimator() {
        return switch (estimatorKey()) {
            case "external" -> "extension-defined (" + provider + ")";
            case "unbiased" -> "unbiased (relative to the scene model)";
            case "unbiased_fast" -> "unbiased (relative to the scene model; non-strict options)";
            case "consistent" -> "consistent (biased for finite samples)";
            default -> "biased (radiance clamp or bounce cap)";
        };
    }

    Properties save() {
        Properties p = new Properties();
        p.setProperty("mode", adaptive ? "ADAPTIVE" : "MANUAL"); p.setProperty("adaptiveMerging", "" + adaptiveMerging);
        p.setProperty("adaptiveWater", "" + adaptiveWater);
        p.setProperty("adaptiveCanopy", "" + adaptiveCanopy);
        if (external()) p.setProperty("photoIntegrator", provider);
        if (adaptiveForce != 0) p.setProperty("adaptiveForce", "" + adaptiveForce);
        p.setProperty("integrator", integrator.name()); p.setProperty("denoiser", denoiser.name()); p.setProperty("devices", devices.name());
        p.setProperty("strict", "" + strict); p.setProperty("samples", "" + samples); p.setProperty("timeLimit", "" + timeLimit);
        p.setProperty("noiseThreshold", "" + noiseThreshold); p.setProperty("stopMetric", stopMetric.name()); p.setProperty("maxDepth", "" + maxDepth); p.setProperty("rrDepth", "" + rrDepth);
        p.setProperty("lightSamples", "" + lightSamples); p.setProperty("bsdfSplits", "" + bsdfSplits); p.setProperty("splitDepth", "" + splitDepth);
        p.setProperty("splitBudget", "" + splitBudget); p.setProperty("dispersion", "" + dispersion); p.setProperty("waterDispersion", "" + waterDispersion);
        p.setProperty("volumes", "" + volumes); p.setProperty("manifold", "" + manifold); p.setProperty("prebake", "" + prebake);
        p.setProperty("fogDensity", "" + fogDensity); p.setProperty("fogHeight", "" + fogHeight); p.setProperty("fogFalloff", "" + fogFalloff);
        p.setProperty("fogAnisotropy", "" + fogAnisotropy); p.setProperty("waterTurbidity", "" + waterTurbidity);
        p.setProperty("filterRadius", "" + filterRadius); p.setProperty("clampRadiance", "" + clampRadiance);
        p.setProperty("mergeRadius", "" + mergeRadius); p.setProperty("mergeAlpha", "" + mergeAlpha); p.setProperty("largeStep", "" + largeStep);
        p.setProperty("width", "" + width); p.setProperty("height", "" + height); p.setProperty("giRange", "" + giRange);
        p.setProperty("shutterAngle", Double.toString(shutter.angle()));
        p.setProperty("timeSamples", Integer.toString(shutter.samples()));
        p.setProperty("interpolate", Boolean.toString(interpolate));
        p.setProperty("seed", "" + seed); p.setProperty("exr", "" + exr); p.setProperty("png", "" + png); p.setProperty("fps", "" + fps);
        p.setProperty("colorExr", "" + colorExr);
        if (cinemaColorExr) p.setProperty("cinemaColorExr","true");
        p.setProperty("look", "" + look); p.setProperty("shaderPack", shaderPack);
        if (!lens.equals(Lens.PINHOLE)) {
            p.setProperty("focusDistance", "" + lens.focus());
            p.setProperty("fNumber", "" + lens.fNumber());
            p.setProperty("sensorWidth", "" + lens.sensorWidth());
            p.setProperty("apertureBlades", "" + lens.blades());
            p.setProperty("bladeAngle", "" + lens.bladeAngle());
            p.setProperty("squeeze", "" + lens.squeeze());
        }
        return p;
    }

    public static OfflineSettings load(Properties p) {
        OfflineSettings s = defaults();
        try {
            s.integrator = Integrator.valueOf(p.getProperty("integrator", s.integrator.name()));
            s.denoiser = Denoiser.valueOf(p.getProperty("denoiser", s.denoiser.name()));
            s.devices = Devices.valueOf(p.getProperty("devices", s.devices.name()));
        } catch (IllegalArgumentException ignored) {}
        // Files from before the mode existed keep what they were set up with: their integrator, by hand (turning old
        // path-tracing jobs into Adaptive ones made a re-render of an old job a different estimator under the same
        // name). New jobs get Adaptive from the defaults (photo()).
        s.provider = p.getProperty("photoIntegrator", "");
        String mode = p.getProperty("mode");
        s.adaptive = mode != null && mode.equals("ADAPTIVE");
        s.adaptiveMerging = b(p, "adaptiveMerging", s.adaptiveMerging);
        s.adaptiveWater = b(p, "adaptiveWater", s.adaptiveWater);
        s.adaptiveCanopy = b(p, "adaptiveCanopy", s.adaptiveCanopy);
        s.adaptiveForce = i(p, "adaptiveForce", 0);
        s.strict = b(p, "strict", s.strict); s.samples = i(p, "samples", s.samples); s.timeLimit = i(p, "timeLimit", s.timeLimit);
        s.noiseThreshold = f(p, "noiseThreshold", s.noiseThreshold);
        try { s.stopMetric = Metric.valueOf(p.getProperty("stopMetric", s.stopMetric.name())); } catch (IllegalArgumentException ignored) {} s.maxDepth = i(p, "maxDepth", s.maxDepth); s.rrDepth = i(p, "rrDepth", s.rrDepth);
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
        s.colorExr = b(p, "colorExr", s.colorExr);
        s.cinemaColorExr = b(p, "cinemaColorExr", s.cinemaColorExr);
        s.look = b(p, "look", s.look);
        double angle = Double.parseDouble(p.getProperty("shutterAngle","0"));
        s.shutter = new Shutter(angle,i(p, "timeSamples", angle == 0 ? 1 : 9));
        s.interpolate = b(p, "interpolate", s.shutter.active());
        Lens base = Lens.PINHOLE;
        s.lens = new Lens(f(p, "focusDistance", base.focus()), f(p, "fNumber", base.fNumber()),
                f(p, "sensorWidth", base.sensorWidth()), i(p, "apertureBlades", base.blades()),
                f(p, "bladeAngle", base.bladeAngle()), f(p, "squeeze", base.squeeze()));
        // files from before the per-job choice: shaderPack=true / false (the real-time pack / none)
        String pack = p.getProperty("shaderPack", s.shaderPack).trim();
        s.shaderPack = pack.equals("true") ? PACK_REALTIME : pack.equals("false") ? "" : pack;
        return s;
    }

    OfflineSettings copy() { return load(save()); }

    private static int i(Properties p, String k, int d) { try { return Integer.parseInt(p.getProperty(k, "" + d).trim()); } catch (NumberFormatException e) { return d; } }
    private static float f(Properties p, String k, float d) { try { return Float.parseFloat(p.getProperty(k, "" + d).trim()); } catch (NumberFormatException e) { return d; } }
    private static boolean b(Properties p, String k, boolean d) { return Boolean.parseBoolean(p.getProperty(k, "" + d).trim()); }
}
