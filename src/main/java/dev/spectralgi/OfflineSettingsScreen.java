package dev.spectralgi;

import dev.spectralgi.api.Shutter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.option.GameOptionsScreen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.TextWidget;
import net.minecraft.util.Formatting;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;

/**
 * Offline render parameters as a scrolling two-column list (vanilla options layout: title on top, Done at the
 * bottom). Edits a queued job, or the defaults used for new photos and recordings. Every button changes the
 * settings object at once and its label shows the new value; the settings are written when the screen closes.
 */
final class OfflineSettingsScreen extends GameOptionsScreen {
    private final RenderQueue.Job job;
    final OfflineSettings s;
    /** A job that is rendering: its settings can be looked at, not changed (every option inactive, nothing saved). */
    private final boolean readOnly;

    OfflineSettingsScreen(Screen parent, RenderQueue.Job job) { this(parent, job, false); }

    OfflineSettingsScreen(Screen parent, RenderQueue.Job job, boolean readOnly) {
        super(parent, MinecraftClient.getInstance().options, Lang.text(readOnly ? "spectralgi.offline.title_view" : "spectralgi.offline.title"));
        this.job = job;
        // a job's settings are edited as a copy and written back on close only while the job is not rendering: a job
        // that started while this screen was open kept rendering with the object being edited (budget, outputs and
        // manifest could differ from what it started with)
        this.s = job != null ? (readOnly ? job.settings : job.settings.copy()) : Settings.offlineDefaults();
        this.readOnly = readOnly;
        GraphicsBridge.loadIntegrators();
    }

    OfflineSettingsScreen(Screen parent, OfflineSettings ignored) { this(parent, (RenderQueue.Job)null); }

    /** The same settings object in a fresh screen (relayout: the vanilla options layout cannot be rebuilt in place). */
    private OfflineSettingsScreen(Screen parent, RenderQueue.Job job, OfflineSettings same) {
        super(parent, MinecraftClient.getInstance().options, Lang.text("spectralgi.offline.title"));
        this.job = job;
        this.s = same;
        this.readOnly = false;
    }

    private void relayout() {
        double scroll = body.getScrollAmount();
        OfflineSettingsScreen next = new OfflineSettingsScreen(parent, job, s);
        MinecraftClient.getInstance().setScreen(next);
        next.body.setScrollAmount(scroll);
    }

    private static String on(boolean v) { return Lang.get(v ? "spectralgi.value.on" : "spectralgi.value.off"); }
    private static String l(String key, Object... args) { return Lang.get(key, args); }
    private static int next(int v, int[] values) { for (int i = 0; i < values.length; ++i) if (values[i] == v) return values[(i + 1) % values.length]; return values[0]; }
    private static float next(float v, float[] values) { for (int i = 0; i < values.length; ++i) if (Math.abs(values[i] - v) < 1e-6f) return values[(i + 1) % values.length]; return values[0]; }

    /** Merge alpha choices (OfflineSettings.MERGE_ALPHAS): the next one after the nearest (old files hold .67 for 2/3). */
    private static float nextAlpha(float v) {
        float[] a = OfflineSettings.MERGE_ALPHAS;
        int best = 0;
        for (int i = 1; i < a.length; ++i) if (Math.abs(a[i] - v) < Math.abs(a[best] - v)) best = i;
        return Math.abs(a[best] - v) < 5e-3f ? a[(best + 1) % a.length] : a[0];
    }
    static String alphaLabel(float v) {
        if (Math.abs(v - 4f / 7f) < 1e-3f) return "4/7 (0.571)";
        if (Math.abs(v - 2f / 3f) < 5e-3f) return "2/3 (0.667)";
        return String.format("%.2f", v);
    }
    /** Shader pack choices for the PNGs: none, the real-time pack, then every pack in <game>/shaderpacks. */
    private static String nextPack(String now) {
        List<String> packs = new ArrayList<>();
        packs.add(""); packs.add(OfflineSettings.PACK_REALTIME);
        packs.addAll(ShaderPack.available());
        if (!packs.contains(now)) packs.add(now);       // an imported job's pack that is not installed
        return packs.get((packs.indexOf(now) + 1) % packs.size());
    }
    static String packLabel(String pack) {
        if (pack.isEmpty()) return l("spectralgi.value.off");
        if (pack.equals(OfflineSettings.PACK_REALTIME)) return l("spectralgi.offline.shader_pack.realtime");
        String name = pack.replaceAll("(?i)\\.zip$", "");
        return name.length() > 16 ? name.substring(0, 15) + "\u2026" : name;
    }

    /** Label of the integrator choice of a job (Adaptive or the manual integrator). */
    static String integratorLabel(OfflineSettings s) {
        if (s.external()) return s.provider;
        return s.adaptive ? l(s.adaptiveMerging ? "spectralgi.integrator.ADAPTIVE" : "spectralgi.integrator.ADAPTIVE_UNBIASED")
                          : l("spectralgi.integrator." + s.integrator.name());
    }

    private ClickableWidget option(String key, Function<OfflineSettings, String> value, Consumer<OfflineSettings> change) {
        return option(key, value, change, false);
    }
    /** relayout: the change shows or hides other options (the list is rebuilt). */
    private ClickableWidget option(String key, Function<OfflineSettings, String> value, Consumer<OfflineSettings> change, boolean relayout) {
        Function<OfflineSettings, Text> label = e -> Text.literal(l("spectralgi.offline." + key) + ": " + value.apply(e));
        ButtonWidget b = ButtonWidget.builder(label.apply(s), w -> {
            change.accept(s);
            if (relayout) { relayout(); return; }
            w.setMessage(label.apply(s));
            refreshEstimator();
        }).width(150).build();
        b.setTooltip(Tooltip.of(Text.literal(l("spectralgi.offline." + key + ".tip"))));
        if (readOnly) b.active = false;
        return b;
    }

    private void section(String key, List<ClickableWidget> options) {
        if (options.isEmpty()) return;
        TextWidget header = new TextWidget(310, 16, Text.literal(l("spectralgi.offline.section." + key)).formatted(Formatting.GOLD), textRenderer);
        body.addWidgetEntry(header, null);
        body.addAll(options);
    }

    /**
     * Hierarchy: the integrator mode first (Adaptive by default; Manual reveals the integrator), then only the
     * options the chosen integrator uses, then output, scene and media.
     */
    @Override
    protected void addOptions() {
        OfflineSettings.Integrator in = s.integrator;
        boolean manual = !s.adaptive;
        boolean pt = manual && (in == OfflineSettings.Integrator.PATH || in == OfflineSettings.Integrator.BRANCHED);
        boolean merging = s.adaptive ? s.adaptiveMerging
                : in == OfflineSettings.Integrator.VCM || in == OfflineSettings.Integrator.PPM || in == OfflineSettings.Integrator.SPPM;

        List<ClickableWidget> integ = new ArrayList<>();
        List<String> names = IntegratorProviders.names();
        if (!names.isEmpty() || s.external()) {
            integ.add(option("provider", e -> e.external() ? e.provider : l("spectralgi.value.off"), e -> {
                int i = e.external() ? names.indexOf(e.provider) + 1 : 0;
                e.provider = i >= names.size() || (i == 0 && e.external()) ? "" : names.get(i);
            }, true));
        }
        if (!s.external()) {
            integ.add(option("mode", e -> l(e.adaptive ? "spectralgi.mode.ADAPTIVE" : "spectralgi.mode.MANUAL"), e -> e.adaptive = !e.adaptive, true));
            if (s.adaptive) {
                integ.add(option("adaptive_estimator", e -> l(e.adaptiveMerging ? "spectralgi.adaptive.consistent" : "spectralgi.adaptive.unbiased"),
                        e -> e.adaptiveMerging = !e.adaptiveMerging, true));
                integ.add(option("adaptive_water", e -> on(e.adaptiveWater), e -> e.adaptiveWater = !e.adaptiveWater));
                integ.add(option("adaptive_canopy", e -> on(e.adaptiveCanopy), e -> e.adaptiveCanopy = !e.adaptiveCanopy));
            } else {
                integ.add(option("integrator", e -> l("spectralgi.integrator." + e.integrator.name()),
                        e -> e.integrator = OfflineSettings.Integrator.values()[(e.integrator.ordinal() + 1) % OfflineSettings.Integrator.values().length], true));
                integ.add(option("estimator", e -> l(e.strict ? "spectralgi.estimator.strict" : "spectralgi.estimator.consistent"), e -> e.strict = !e.strict, true));
            }
        }
        section("integrator", integ);

        if (!s.external()) {
            List<ClickableWidget> tune = new ArrayList<>();
            if (manual) {
                if (!s.strict) tune.add(option("depth", e -> e.maxDepth == 0 ? l("spectralgi.value.roulette") : "" + e.maxDepth,
                        e -> e.maxDepth = next(e.maxDepth, new int[]{0, 2, 4, 8, 16, 32, 64})));
                tune.add(option("rr", e -> "" + e.rrDepth, e -> e.rrDepth = e.rrDepth >= 8 ? 1 : e.rrDepth + 1));
            }
            if (pt) {
                tune.add(option("lights", e -> "" + e.lightSamples, e -> e.lightSamples = next(e.lightSamples, new int[]{1, 2, 4, 8, 16})));
                tune.add(option("manifold", e -> on(e.manifold), e -> e.manifold = !e.manifold));
            }
            if (manual && in == OfflineSettings.Integrator.BRANCHED) {
                tune.add(option("branching", e -> e.bsdfSplits <= 1 ? l("spectralgi.value.off") : e.bsdfSplits + " x / " + e.splitDepth,
                        e -> { if (e.bsdfSplits >= 4 && e.splitDepth >= 3) { e.bsdfSplits = 2; e.splitDepth = 1; }
                               else if (e.splitDepth < 3) e.splitDepth++; else { e.bsdfSplits++; e.splitDepth = 1; } }));
                tune.add(option("budget", e -> "" + e.splitBudget, e -> e.splitBudget = next(e.splitBudget, new int[]{2, 4, 8, 16, 32, 64})));
            }
            if (merging) {
                tune.add(option("merge_radius", e -> String.format("%.3f", e.mergeRadius), e -> e.mergeRadius = next(e.mergeRadius, new float[]{.01f, .02f, .05f, .1f, .2f, .5f})));
                tune.add(option("merge_alpha", e -> alphaLabel(e.mergeAlpha), e -> e.mergeAlpha = nextAlpha(e.mergeAlpha)));
            }
            if (manual && in == OfflineSettings.Integrator.MLT)
                tune.add(option("large_step", e -> String.format("%.2f", e.largeStep), e -> e.largeStep = next(e.largeStep, new float[]{.1f, .2f, .3f, .5f})));
            if (manual && !s.strict)
                tune.add(option("clamp", e -> e.clampRadiance == 0 ? l("spectralgi.value.off") : String.format("%.0f", e.clampRadiance),
                        e -> e.clampRadiance = next(e.clampRadiance, new float[]{0f, 10f, 30f, 100f})));
            section(s.adaptive ? "adaptive" : "integrator_options", tune);
        }

        List<ClickableWidget> stop = new ArrayList<>();
        stop.add(option("samples", e -> e.samples == 0 ? l("spectralgi.value.unlimited") : "" + e.samples,
                e -> e.samples = next(e.samples, new int[]{16, 64, 256, 1024, 4096, 16384, 0})));
        stop.add(option("time", e -> e.timeLimit == 0 ? l("spectralgi.value.none") : e.timeLimit + " s",
                e -> e.timeLimit = next(e.timeLimit, new int[]{0, 30, 60, 300, 900, 1800, 3600, 7200})));
        stop.add(option("stop_metric", e -> l("spectralgi.metric." + e.stopMetric.name()), e -> {
            e.stopMetric = OfflineSettings.Metric.values()[(e.stopMetric.ordinal() + 1) % OfflineSettings.Metric.values().length];
            float[] t = OfflineSettings.thresholds(e.stopMetric);
            if (e.noiseThreshold > 0) e.noiseThreshold = t[Math.min(3, t.length - 1)];       // a typical value of the new metric
        }, true));
        stop.add(option("noise", e -> thresholdLabel(e), e -> e.noiseThreshold = next(e.noiseThreshold, OfflineSettings.thresholds(e.stopMetric))));
        if (!s.external()) stop.add(option("devices", e -> l("spectralgi.devices." + e.devices.name()),
                e -> e.devices = OfflineSettings.Devices.values()[(e.devices.ordinal() + 1) % OfflineSettings.Devices.values().length]));
        section("budget", stop);

        List<ClickableWidget> out = new ArrayList<>();
        boolean cinema = job != null && job.type.equals("cinema");
        out.add(option(job == null ? "photo_denoiser" : "denoiser",
                e -> denoiserLabel(e.denoiser, cinema), e -> e.denoiser = nextDenoiser(e.denoiser, cinema)));
        out.add(option("resolution", e -> e.width == 0 ? l("spectralgi.value.display") : e.width + "x" + e.height, e -> {
            int[][] sizes = {{0, 0}, {1280, 720}, {1920, 1080}, {2560, 1440}, {2560, 1600}, {3840, 2160}};
            int i = 0; while (i < sizes.length && !(sizes[i][0] == e.width && sizes[i][1] == e.height)) ++i;
            int[] n = sizes[(i + 1) % sizes.length]; e.width = n[0]; e.height = n[1]; }));
        out.add(option("filter", e -> String.format("%.1f", e.filterRadius), e -> e.filterRadius = e.filterRadius >= 2.5f ? .5f : e.filterRadius + .5f));
        out.add(option("files", e -> e.png ? (e.exr ? "EXR + PNG" : "PNG") : "EXR", e -> {
            if (e.exr && e.png) e.exr = false;
            else if (e.png) { e.png = false; e.exr = true; }
            else { e.exr = true; e.png = true; }
        }, true));
        if (!cinema && s.exr) out.add(option("color_exr", e -> on(e.colorExr), e -> e.colorExr = !e.colorExr));
        if (cinema && s.exr) out.add(option("movie_rgb", e -> on(e.cinemaColorExr), e -> e.cinemaColorExr = !e.cinemaColorExr));
        if (s.png) {
            out.add(option("look", e -> on(e.look), e -> e.look = !e.look));
            out.add(option("shader_pack", e -> packLabel(e.shaderPack), e -> e.shaderPack = nextPack(e.shaderPack)));
        }
        out.add(option("seed", e -> "" + e.seed, e -> e.seed = e.seed % 16 + 1));
        section("output", out);

        if (job == null || cinema) {
            var movie = new ArrayList<ClickableWidget>();
            movie.add(option("fps", e -> "" + e.fps, e -> e.fps = next(e.fps, new int[]{24, 25, 30, 48, 60})));
            movie.add(option("shutter", e -> e.shutter.active() ? String.format("%.0f°",e.shutter.angle())
                    : l("spectralgi.value.off"), e -> {
                int angle = next((int)e.shutter.angle(),new int[]{0,180,270,360,45,90});
                if (angle == 0) e.shutter = Shutter.INSTANT;
                else {
                    if (!e.shutter.active()) e.interpolate = true;
                    e.shutter = new Shutter(angle,e.shutter.active() ? e.shutter.samples() : 9);
                }
            },true));
            if (s.shutter.active())
                movie.add(option("time_samples", e -> "" + e.shutter.samples(),
                        e -> e.shutter = new Shutter(e.shutter.angle(),next(e.shutter.samples(),new int[]{3,5,9,17,33,65}))));
            movie.add(option("interpolate", e -> on(e.interpolate), e -> e.interpolate = !e.interpolate));
            if (job == null) movie.add(option("movie_denoiser", e -> denoiserLabel(e.movieDenoiser, true),
                    e -> e.movieDenoiser = nextDenoiser(e.movieDenoiser, true)));
            section("movie", movie);
        }
        lensOptions();

        List<ClickableWidget> scene = new ArrayList<>();
        scene.add(option("gi_range", e -> l("spectralgi.value.chunks", e.giRange), e -> e.giRange = e.giRange >= 24 ? 2 : e.giRange + 2));
        scene.add(option("volumes", e -> on(e.volumes), e -> e.volumes = !e.volumes));
        scene.add(option("fog", e -> e.fogDensity == 0 ? l("spectralgi.value.scene") : String.format("%.3f", e.fogDensity),
                e -> e.fogDensity = next(e.fogDensity, new float[]{0f, .005f, .01f, .02f, .04f, .08f}), true));
        if (s.fogDensity > 0) {
            scene.add(option("fog_height", e -> String.format("%.0f", e.fogHeight), e -> e.fogHeight = next(e.fogHeight, new float[]{48f, 56f, 64f, 72f, 80f, 96f})));
            scene.add(option("fog_falloff", e -> String.format("%.0f", e.fogFalloff), e -> e.fogFalloff = next(e.fogFalloff, new float[]{2f, 4f, 8f, 16f, 32f})));
            scene.add(option("fog_g", e -> String.format("%.2f", e.fogAnisotropy), e -> e.fogAnisotropy = next(e.fogAnisotropy, new float[]{0f, .3f, .6f, .75f, .9f})));
        }
        scene.add(option("turbidity", e -> String.format("%.3f", e.waterTurbidity), e -> e.waterTurbidity = next(e.waterTurbidity, new float[]{0f, .006f, .012f, .025f, .05f})));
        scene.add(option("dispersion", e -> on(e.dispersion), e -> e.dispersion = !e.dispersion));
        scene.add(option("water_dispersion", e -> on(e.waterDispersion), e -> e.waterDispersion = !e.waterDispersion));
        if (!s.external()) scene.add(option("prebake", e -> on(e.prebake), e -> e.prebake = !e.prebake));
        section("scene", scene);
    }

    private static String denoiserLabel(OfflineSettings.Denoiser d, boolean cinema) {
        if (!cinema && d == OfflineSettings.Denoiser.OPTIX_TEMPORAL) d = OfflineSettings.Denoiser.OIDN;
        return l("spectralgi.offline.denoiser." + d.name());
    }

    private static OfflineSettings.Denoiser nextDenoiser(OfflineSettings.Denoiser d, boolean cinema) {
        return switch (d) {
            case NONE -> OfflineSettings.Denoiser.OIDN;
            case OIDN -> cinema ? OfflineSettings.Denoiser.OPTIX_TEMPORAL : OfflineSettings.Denoiser.NONE;
            case OPTIX_TEMPORAL -> OfflineSettings.Denoiser.NONE;
        };
    }

    private void lensOptions() {
        List<ClickableWidget> lens = new ArrayList<>();
        lens.add(option("aperture", e -> e.lens.enabled() ? "f/" + e.lens.fNumber() : l("spectralgi.offline.pinhole"),
                e -> e.lens = e.lens.atStop(next(e.lens.fNumber(), new float[]{0, 1.4f, 2, 2.8f, 4, 5.6f, 8, 11, 16, .5f, .7f, 1}))));
        lens.add(option("focus", e -> "" + e.lens.focus(), e -> e.lens = e.lens.focusAt(next(e.lens.focus(),
                new float[]{.25f, .4f, .5f, .75f, 1, 1.25f, 1.5f, 2, 2.5f, 3, 4, 5, 6, 8, 12, 16, 24, 48, 96, 1000}))));
        lens.add(option("sensor_width", e -> e.lens.sensorWidth() + " mm", e -> e.lens = e.lens.sensor(next(
                e.lens.sensorWidth(), new float[]{16, 24, 36, 55, 70, 120, 180}))));
        lens.add(option("blades", e -> e.lens.blades() == 0 ? l("spectralgi.offline.disk") : "" + e.lens.blades(),
                e -> e.lens = e.lens.aperture(next(e.lens.blades(), new int[]{0, 3, 4, 5, 6, 7, 8, 9, 11, 16}),
                        e.lens.bladeAngle(), e.lens.squeeze())));
        lens.add(option("blade_angle", e -> e.lens.bladeAngle() + "°",
                e -> e.lens = e.lens.aperture(e.lens.blades(), (e.lens.bladeAngle() + 15) % 360, e.lens.squeeze())));
        lens.add(option("squeeze", e -> "" + e.lens.squeeze(), e -> e.lens = e.lens.aperture(e.lens.blades(),
                e.lens.bladeAngle(), next(e.lens.squeeze(), new float[]{.5f, .667f, .75f, 1, 1.33f, 1.5f, 2}))));
        section("lens", lens);
    }

    static String thresholdLabel(OfflineSettings e) {
        if (e.noiseThreshold == 0) return l("spectralgi.value.off");
        return switch (e.stopMetric) {
            case NOISE -> String.format("%.3f", e.noiseThreshold);
            case RELMSE -> String.format("%.0e", e.noiseThreshold);
            case MAPE, RMSE -> String.format("%.1f%%", 100 * e.noiseThreshold);
        };
    }
    private Text estimator = Text.empty();
    private void refreshEstimator() {
        estimator = Text.literal(l("spectralgi.offline.class", l("spectralgi.class." + s.estimatorKey()))
                + (job != null ? "  (" + job.id + ")" : "  (" + l("spectralgi.offline.defaults") + ")"));
    }

    @Override
    protected void init() {
        super.init();
        refreshEstimator();
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, estimator, width / 2, layout.getHeaderHeight() - 11, 0xA0A0A0);
    }

    @Override
    public boolean shouldPause() { return false; }

    @Override
    public void close() {
        if (readOnly) { super.close(); return; }
        if (job != null) {
            if (job.status.equals("rendering")) SpectralClient.LOG.info("Job {} started rendering while its settings were open: changes discarded", job.id);
            else { job.settings = s; RenderQueue.save(job); }
        } else Settings.saveOfflineDefaults(s);
        super.close();
    }
}
