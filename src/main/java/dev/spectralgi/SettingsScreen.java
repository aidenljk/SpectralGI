package dev.spectralgi;

import java.util.function.Supplier;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;

/**
 * F7: renderer options. The panel is centred and sized from the current GUI scale, the game keeps running
 * behind it (no pause, no blur) so every change is visible at once; saved when the screen closes.
 */
final class SettingsScreen extends Screen {
    private static final int[] QUALITY = {-1, 0, 1, 2, 3, 5};
    private static final String[] QUALITY_KEYS = {"performance", "balanced", "quality", "ultra_performance", "", "dlaa"};
    private static final String[] DENOISERS = {"off", "optix", "dlss"};
    private static final float[] HAZE = {0, .001f, .002f, .004f, .01f, .02f, .05f};
    private static final int ROWS = 9, TITLE = 20, STATUS = 16;
    private int ROW = 24;                     // shrinks to 20 on short screens (9 rows fit 720p at GUI scale 3)
    private final java.util.List<Runnable> refresh = new java.util.ArrayList<>();
    private final Screen parent;
    private int panelLeft, panelTop, panelRight, panelBottom;

    SettingsScreen(Screen parent) {
        super(dev.spectralgi.Lang.text("spectralgi.settings.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        // Two columns of at most 180 px that always fit, the whole block centred vertically.
        refresh.clear();
        ROW = Math.max(20, Math.min(24, (height - 8 - TITLE - STATUS) / (ROWS + 1)));
        int column = Math.max(90, Math.min(180, (width - 24) / 2 - 4));
        int content = TITLE + ROWS * ROW + STATUS + ROW;
        int top = Math.max(4, (height - content) / 2);
        int left = width / 2 - column - 4, right = width / 2 + 4;
        panelLeft = left - 8; panelRight = right + column + 8;
        panelTop = top - 6; panelBottom = top + content + 2;
        int y = top + TITLE;
        // Picture preset: fixes the integrator configuration (Adaptive keeps adjusting it); any manual change -> Custom.
        addDrawableChild(ButtonWidget.builder(presetLabel(), b -> {
            Presets.Preset[] all = Presets.Preset.values();
            Presets.Preset p = all[(Presets.preset.ordinal() + 1) % all.length];
            Presets.apply(p);
            Settings.put("bounces", SpectralClient.bounces); Settings.put("flags", SpectralClient.flags);
            Settings.put("dlssQuality", SpectralClient.dlssQuality); Settings.put("neuralCache", SpectralClient.neuralCache);
            Settings.put("denoiser", SpectralClient.denoiser); Settings.put("reference", SpectralClient.reference);
            clearAndInit();
        }).dimensions(left, y, right + column - left, 20).tooltip(net.minecraft.client.gui.tooltip.Tooltip.of(
                dev.spectralgi.Lang.text("spectralgi.preset." + Presets.preset.name() + ".tip"))).build());
        y += ROW;
        option(left, y, column, () -> dev.spectralgi.Lang.text("spectralgi.settings.denoiser",
                       dev.spectralgi.Lang.text("spectralgi.denoiser." + DENOISERS[SpectralClient.denoiser])),
               () -> { SpectralClient.denoiser = (SpectralClient.denoiser + 1) % 3; Settings.put("denoiser", SpectralClient.denoiser); });
        option(right, y, column, () -> dev.spectralgi.Lang.text("spectralgi.settings.dlss_mode", SpectralClient.dlssQuality < 0
                       ? dev.spectralgi.Lang.text("spectralgi.dlss.auto") : dev.spectralgi.Lang.text("spectralgi.dlss." + QUALITY_KEYS[SpectralClient.dlssQuality])),
               () -> { SpectralClient.dlssQuality = next(QUALITY, SpectralClient.dlssQuality); Settings.put("dlssQuality", SpectralClient.dlssQuality); });
        y += ROW;
        option(left, y, column, () -> dev.spectralgi.Lang.text("spectralgi.settings.bounces", SpectralClient.bounces),
               () -> { SpectralClient.bounces = SpectralClient.bounces >= 12 ? 2 : SpectralClient.bounces + 1; Settings.put("bounces", SpectralClient.bounces); });
        flag(right, y, column, "gi", 1);
        y += ROW;
        flag(left, y, column, "caustics", 2);
        flag(right, y, column, "dispersion", 4);
        y += ROW;
        free(left, y, column, () -> dev.spectralgi.Lang.text("spectralgi.settings.haze", CameraFrame.haze == 0 ? ScreenTexts.OFF
                       : Text.literal(String.format("%.3f", CameraFrame.haze))),
               () -> { CameraFrame.haze = next(HAZE, CameraFrame.haze); Settings.put("haze", CameraFrame.haze); });
        free(right, y, column, () -> dev.spectralgi.Lang.text("spectralgi.settings.exposure", String.format("%+.2f", CameraFrame.ev)),
               () -> CameraFrame.stepExposure(hasShiftDown()));
        y += ROW;
        option(left, y, column, () -> dev.spectralgi.Lang.text("spectralgi.settings.reference", ScreenTexts.onOrOff(SpectralClient.reference)),
               () -> { SpectralClient.reference = !SpectralClient.reference; Settings.put("reference", SpectralClient.reference); });
        option(right, y, column, () -> dev.spectralgi.Lang.text("spectralgi.settings.neural_cache", ScreenTexts.onOrOff(SpectralClient.neuralCache)),
               () -> { SpectralClient.neuralCache = !SpectralClient.neuralCache; Settings.put("neuralCache", SpectralClient.neuralCache); });
        y += ROW;
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.settings.photo"), b -> PhotoMode.capture(client))
                .dimensions(left, y, column, 20).build());
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.settings.queue"), b -> client.setScreen(new RenderQueueScreen(this)))
                .dimensions(right, y, column, 20).build());
        y += ROW;
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.settings.cinema"), b -> client.setScreen(new CinemaScreen(this)))
                .dimensions(left, y, column, 20).build());
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.settings.offline"), b -> client.setScreen(new OfflineSettingsScreen(this, OfflineSettings.defaults())))
                .dimensions(right, y, column, 20).build());
        y += ROW;
        // shader pack (post-processing of the traced image, ShaderPost): off or one of the packs in <game>/shaderpacks
        free(left, y, column, () -> dev.spectralgi.Lang.text("spectralgi.settings.shader_pack", ShaderPost.enabled && !ShaderPost.packName.isEmpty()
                       ? Text.literal(textRenderer.trimToWidth(ShaderPost.packName.replaceAll("(?i)\\.zip$", ""), column - 60))
                       : dev.spectralgi.Lang.text("spectralgi.settings.shader_pack.off")),
               () -> {
                   java.util.List<String> packs = new java.util.ArrayList<>();
                   packs.add("");
                   packs.addAll(ShaderPack.available());
                   String now = ShaderPost.enabled ? ShaderPost.packName : "";
                   String next = packs.get((Math.max(0, packs.indexOf(now)) + 1) % packs.size());
                   ShaderPost.enabled = !next.isEmpty();
                   if (!next.isEmpty()) ShaderPost.packName = next;
                   Settings.put("shaderPack", ShaderPost.packName); Settings.put("shaderPackOn", ShaderPost.enabled);
                   ShaderPost.reload();
               });
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.settings.more"), b -> client.setScreen(new MoreScreen(this)))
                .dimensions(right, y, column, 20).build());
        y += ROW + STATUS;
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.settings.reset"), b -> { resetDefaults(); clearAndInit(); })
                .dimensions(left, y, column, 20).build());
        addDrawableChild(ButtonWidget.builder(ScreenTexts.DONE, b -> close()).dimensions(right, y, column, 20).build());
    }

    private static Text presetLabel() {
        return dev.spectralgi.Lang.text("spectralgi.settings.preset", dev.spectralgi.Lang.text("spectralgi.preset." + Presets.preset.name()));
    }

    private void resetDefaults() {
        Presets.preset = Presets.Preset.BALANCED; Settings.remove("preset");
        SpectralClient.denoiser = 2; SpectralClient.dlssQuality = -1; SpectralClient.bounces = 5; SpectralClient.flags = 7;
        SpectralClient.reference = false; SpectralClient.neuralCache = false; CameraFrame.haze = 0; CameraFrame.ev = 0;
        CameraFrame.manual = 0; CameraFrame.aerialStrength = CameraFrame.DEFAULT_AERIAL;
        for (String key : new String[]{"denoiser", "dlssQuality", "bounces", "flags", "reference", "neuralCache", "haze", "exposure",
                                       "manualExposure", "aerialStrength"})
            Settings.remove(key);
    }

    private void option(int x, int y, int w, Supplier<Text> label, Runnable action) {
        ButtonWidget button = addDrawableChild(ButtonWidget.builder(label.get(), b -> {
            action.run(); b.setMessage(label.get());
            if (Presets.preset != Presets.Preset.CUSTOM) { Presets.manual(); clearAndInit(); }
        }).dimensions(x, y, w, 20).build());
        refresh.add(() -> button.setMessage(label.get()));   // the Adaptive preset changes options while the screen is open
    }

    /** Options outside the presets (haze, exposure). */
    private void free(int x, int y, int w, Supplier<Text> label, Runnable action) {
        addDrawableChild(ButtonWidget.builder(label.get(), b -> { action.run(); b.setMessage(label.get()); }).dimensions(x, y, w, 20).build());
    }

    private void flag(int x, int y, int w, String name, int bit) {
        option(x, y, w, () -> dev.spectralgi.Lang.text("spectralgi.settings." + name, ScreenTexts.onOrOff((SpectralClient.flags & bit) != 0)),
               () -> { SpectralClient.flags ^= bit; Settings.put("flags", SpectralClient.flags); });
    }

    private static int next(int[] values, int current) {
        for (int i = 0; i < values.length; ++i) if (values[i] == current) return values[(i + 1) % values.length];
        return values[0];
    }

    private static float next(float[] values, float current) {
        for (int i = 0; i < values.length; ++i) if (Math.abs(values[i] - current) < 1e-6f) return values[(i + 1) % values.length];
        return values[0];
    }

    @Override
    public void tick() { for (Runnable r : refresh) r.run(); }

    @Override
    public boolean shouldPause() { return false; }

    /** Only a translucent panel behind the controls: the traced scene stays sharp and live. */
    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(panelLeft, panelTop, panelRight, panelBottom, 0xA0101418);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, panelTop + 10, 0xFFFFFF);
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(SpectralClient.statusLine(), panelRight - panelLeft - 8)), width / 2,
                panelBottom - ROW - STATUS + 2, 0xA0A0A0);
    }

    @Override
    public void close() {
        Settings.save();
        if (client != null) client.setScreen(parent);
    }
}
