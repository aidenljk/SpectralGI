package dev.spectralgi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;

/** Recording control and keyframe authoring on the latest recording; queues cinematic renders. */
final class CinemaScreen extends Screen {
    private final Screen parent;

    CinemaScreen(Screen parent) {
        super(dev.spectralgi.Lang.text("spectralgi.cinema.title"));
        this.parent = parent;
    }

    static void toggleRecording(MinecraftClient client) {
        try {
            if (Cinema.recording()) {
                Path done = Cinema.stopRecording();
                if (client.player != null) client.player.sendMessage(dev.spectralgi.Lang.text("spectralgi.cinema.saved", String.valueOf(done)), false);
            } else {
                OfflineSettings s = Settings.offlineDefaults();
                Cinema.startRecording(s.giRange, client.getFramebuffer().viewportWidth, client.getFramebuffer().viewportHeight);
                if (client.player != null) client.player.sendMessage(dev.spectralgi.Lang.text("spectralgi.cinema.recording", 0), true);
            }
        } catch (IOException | RuntimeException e) {
            SpectralClient.LOG.warn("Recording toggle failed", e);
        }
    }

    static Path latestRecording() {
        if (!Files.isDirectory(Cinema.RECORDINGS)) return null;
        try (Stream<Path> dirs = Files.list(Cinema.RECORDINGS)) {
            return dirs.filter(Files::isDirectory).max(Comparator.naturalOrder()).orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    protected void init() {
        int w = 220, x = width / 2 - w / 2, y = height / 2 - 60;
        addDrawableChild(ButtonWidget.builder(Text.translatable(Cinema.recording() ? "spectralgi.cinema.stop" : "spectralgi.cinema.record"),
                b -> { toggleRecording(client); clearAndInit(); }).dimensions(x, y, w, 20).build());
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.cinema.key"), b -> addKeyframe()).dimensions(x, y + 24, w, 20).build());
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.cinema.clear"), b -> clearKeyframes()).dimensions(x, y + 48, w, 20).build());
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.cinema.render"), b -> queueRender()).dimensions(x, y + 72, w, 20).build());
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.queue.open"), b -> client.setScreen(new RenderQueueScreen(this))).dimensions(x, y + 96, w, 20).build());
        addDrawableChild(ButtonWidget.builder(ScreenTexts.DONE, b -> close()).dimensions(x, y + 128, w, 20).build());
    }

    /** Keyframe at the current camera; its time is the next whole second after the last keyframe. */
    private void addKeyframe() {
        Path rec = latestRecording();
        if (rec == null || client.player == null) return;
        try {
            List<Cinema.Keyframe> keys = new ArrayList<>(Cinema.readTrack(rec));
            float time = keys.isEmpty() ? 0f : keys.get(keys.size() - 1).time() + 2f;
            var cam = client.gameRenderer.getCamera();
            var pos = cam.getPos();
            keys.add(new Cinema.Keyframe(time, pos.x, pos.y, pos.z, cam.getYaw(), cam.getPitch(), client.options.getFov().getValue()));
            Cinema.writeTrack(rec, keys);
        } catch (IOException e) {
            SpectralClient.LOG.warn("Keyframe failed", e);
        }
    }

    private void clearKeyframes() {
        Path rec = latestRecording();
        if (rec == null) return;
        try { Files.deleteIfExists(rec.resolve("track.txt")); } catch (IOException ignored) {}
    }

    private void queueRender() {
        Path rec = latestRecording();
        if (rec == null) return;
        RenderQueue.Job job = new RenderQueue.Job();
        job.id = "cinema-" + rec.getFileName();
        job.type = "cinema"; job.scene = rec;
        job.settings = Settings.offlineDefaults();
        if (job.settings.denoiser == OfflineSettings.Denoiser.OIDN) job.settings.denoiser = OfflineSettings.Denoiser.OPTIX_TEMPORAL;
        RenderQueue.add(job);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, height / 2 - 84, 0xFFFFFF);
        Path rec = latestRecording();
        String info = rec == null ? "-" : rec.getFileName().toString();
        try { if (rec != null) info = Lang.get("spectralgi.cinema.keyframes", info, Cinema.readTrack(rec).size()); } catch (IOException ignored) {}
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(info), width / 2, height / 2 - 72, 0xA0A0A0);
    }

    @Override
    public boolean shouldPause() { return false; }

    @Override
    public void close() { client.setScreen(parent); }
}
