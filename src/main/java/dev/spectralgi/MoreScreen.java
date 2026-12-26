package dev.spectralgi;

import java.util.function.Supplier;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;

/** F7 -> More: renderer extras outside the picture presets, and the shader pack's state. Saved when the screen closes. */
final class MoreScreen extends Screen {
    private final Screen parent;
    private int panelLeft, panelTop, panelRight, panelBottom, statusY;

    MoreScreen(Screen parent) {
        super(Lang.text("spectralgi.more.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int column = Math.max(90, Math.min(180, (width - 24) / 2 - 4));
        int rows = 7, row = Math.max(21, Math.min(24, (height - 60) / (rows + 2)));
        int content = 22 + rows * row + 14 + row;
        int top = Math.max(4, (height - content) / 2);
        int left = width / 2 - column - 4, right = width / 2 + 4;
        panelLeft = left - 8; panelRight = right + column + 8; panelTop = top - 6; panelBottom = top + content + 2;
        int y = top + 22;
        toggle(left, y, column, () -> Lang.text("spectralgi.more.restir", ScreenTexts.onOrOff(SpectralClient.restir)),
               () -> { SpectralClient.restir = !SpectralClient.restir; Settings.put("restir", SpectralClient.restir); });
        toggle(right, y, column, () -> Lang.text("spectralgi.more.restir_gi", ScreenTexts.onOrOff(SpectralClient.restirGi)),
               () -> { SpectralClient.restirGi = !SpectralClient.restirGi; Settings.put("restirGi", SpectralClient.restirGi); });
        y += row;
        toggle(left, y, column, () -> Lang.text("spectralgi.more.entities",
                LiveEntities.enabled ? Lang.text("spectralgi.more.visibility." + LiveEntities.traced) : ScreenTexts.OFF),
                LiveEntities::cycle);
        toggle(right, y, column, () -> Lang.text("spectralgi.more.self_shadow", ScreenTexts.onOrOff(LiveEntities.selfShadow)),
               () -> { LiveEntities.selfShadow = !LiveEntities.selfShadow; Settings.put("selfShadow", LiveEntities.selfShadow); });
        y += row;
        toggle(left, y, column, () -> Lang.text("spectralgi.more.look", ScreenTexts.onOrOff(CameraFrame.lightLook)),
               () -> { CameraFrame.lightLook = !CameraFrame.lightLook; Settings.put("lightLook", CameraFrame.lightLook); });
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.more.pack_reload"), b -> ShaderPost.reload())
                .dimensions(right, y, column, 20).build());
        y += row;
        toggle(left, y, column, () -> Lang.text("spectralgi.more.far_field", ScreenTexts.onOrOff(FarField.enabled)),
               () -> { FarField.enabled = !FarField.enabled; Settings.put("farField", FarField.enabled); });
        toggle(right, y, column, () -> Lang.text("spectralgi.more.sun_tilt", Math.round(CameraFrame.sunTilt)),
               () -> {
                   float[] steps = {0, 15, 30, 45};
                   int next = 0;
                   for (int i = 0; i < steps.length; ++i) if (Math.abs(steps[i] - CameraFrame.sunTilt) < .5f) next = (i + 1) % steps.length;
                   CameraFrame.sunTilt = steps[next];
                   Settings.put("sunTilt", CameraFrame.sunTilt);
               });
        y += row;
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.more.pack_folder"), b -> {
            try { java.nio.file.Files.createDirectories(ShaderPack.directory()); } catch (java.io.IOException ignored) {}
            net.minecraft.util.Util.getOperatingSystem().open(ShaderPack.directory().toFile());
        }).dimensions(left, y, column, 20).build());
        // Traced distance: auto = the render distance (up to traceRadiusMax), or a fixed number of sections.
        toggle(right, y, column, () -> Lang.text("spectralgi.more.trace_distance", Scene.traceSetting == 0
                        ? Lang.text("spectralgi.more.trace_auto", Scene.radius()).getString() : String.valueOf(Scene.traceSetting)),
               () -> {
                   int[] steps = {0, 5, 6, 8, 10, 12};
                   int next = 0;
                   for (int i = 0; i < steps.length; ++i) if (steps[i] == Scene.traceSetting) next = (i + 1) % steps.length;
                   Scene.traceSetting = steps[next];
                   Settings.put("traceRadius", Scene.traceSetting);
               });
        y += row;
        // Scattering vertices of paths whose first hit lies beyond the near tier (Scene.NEAR sections).
        toggle(left, y, column, () -> Lang.text("spectralgi.more.far_bounces", CameraFrame.farBounces),
               () -> {
                   int[] steps = {1, 2, 3, 4, 6, 12};
                   int next = 0;
                   for (int i = 0; i < steps.length; ++i) if (steps[i] == CameraFrame.farBounces) next = (i + 1) % steps.length;
                   CameraFrame.farBounces = steps[next];
                   Settings.put("farBounces", CameraFrame.farBounces);
               });
        // Strength of the shader pack's look: 100% = as the pack draws it, more exaggerates its difference to our picture.
        toggle(right, y, column, () -> Lang.text("spectralgi.more.pack_strength", Math.round(ShaderPost.strength * 100)),
               () -> {
                   float[] steps = {.5f, 1f, 1.5f, 2f};
                   int next = 1;
                   for (int i = 0; i < steps.length; ++i) if (Math.abs(steps[i] - ShaderPost.strength) < .01f) next = (i + 1) % steps.length;
                   ShaderPost.strength = steps[next];
                   Settings.put("shaderPackStrength", ShaderPost.strength);
               });
        y += row;
        toggle(left, y, column, () -> Lang.text("spectralgi.more.aerial", Math.round(CameraFrame.aerialStrength * 100)),
               () -> {
                   float[] steps = {0, .04f, .07f, .12f, .20f};
                   int next = 0;
                   for (int i = 0; i < steps.length; ++i) if (steps[i] > CameraFrame.aerialStrength) { next = i; break; }
                   CameraFrame.aerialStrength = steps[next];
                   Settings.put("aerialStrength", CameraFrame.aerialStrength);
               });
        toggle(right, y, column, () -> Lang.text("spectralgi.more.exposure_lock", ScreenTexts.onOrOff(CameraFrame.manual > 0)),
               CameraFrame::lockExposure);
        y += row;
        statusY = y + 4;
        y += 14;
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.environment.title"),
                b -> client.setScreen(new EnvironmentScreen(this))).dimensions(left, y + row - 20, column, 20).build());
        addDrawableChild(ButtonWidget.builder(ScreenTexts.DONE, b -> close()).dimensions(right, y + row - 20, column, 20).build());
    }

    private void toggle(int x, int y, int w, Supplier<Text> label, Runnable action) {
        addDrawableChild(ButtonWidget.builder(label.get(), b -> { action.run(); b.setMessage(label.get()); }).dimensions(x, y, w, 20).build());
    }

    @Override
    public boolean shouldPause() { return false; }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(panelLeft, panelTop, panelRight, panelBottom, 0xA0101418);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, panelTop + 10, 0xFFFFFF);
        String state = ShaderPost.packName.isEmpty() || !ShaderPost.enabled ? Lang.text("spectralgi.more.pack_none").getString()
                : ShaderPost.packName + (ShaderPost.status().isEmpty() ? "" : " - " + ShaderPost.status());
        Text line = Lang.text("spectralgi.more.pack_status", state);
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(line.getString(), panelRight - panelLeft - 8)),
                width / 2, statusY, 0xA0A0A0);
    }

    @Override
    public void close() {
        Settings.save();
        if (client != null) client.setScreen(parent);
    }
}
