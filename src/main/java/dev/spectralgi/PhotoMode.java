package dev.spectralgi;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

/** F9 / settings button: captures the traced scene and queues a photo job (rendered by the render queue). */
final class PhotoMode {
    private PhotoMode() {}
    private static final java.util.Set<String> TAKEN = new java.util.HashSet<>();     // ids handed out this session

    static void capture(MinecraftClient client) {
        if (client == null || client.world == null) return;
        try {
            GraphicsBridge.loadIntegrators();
            OfflineSettings settings = Settings.offlineDefaults();
            int w = settings.width > 0 ? settings.width : client.getFramebuffer().viewportWidth;
            int h = settings.height > 0 ? settings.height : client.getFramebuffer().viewportHeight;
            SceneSnapshot scene = SceneSnapshot.capture(settings.giRange, w, h);
            // ids from the clock collide within one second: the second photo overwrote the first one's scene and outputs
            String base = "photo-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")), id;
            Path file;
            synchronized (TAKEN) {
                id = RenderQueue.uniqueId(base);
                for (int n = 2; TAKEN.contains(id) || java.nio.file.Files.exists(RenderQueue.ROOT.resolve("scenes").resolve(id + ".sgscene")); ++n)
                    id = RenderQueue.uniqueId(base + "-" + n);
                TAKEN.add(id);
                file = RenderQueue.ROOT.resolve("scenes").resolve(id + ".sgscene");
            }
            final String jobId = id;
            Thread saver = new Thread(() -> {
                try {
                    scene.save(file);
                    RenderQueue.Job job = new RenderQueue.Job();
                    job.id = jobId; job.scene = file; job.settings = settings;
                    RenderQueue.add(job);
                } catch (Exception e) {
                    SpectralClient.LOG.warn("Photo capture failed", e);
                }
            }, "SpectralGI photo save");
            saver.setDaemon(false);                 // finish writing the scene even if the game is closing
            saver.start();
            if (client.player != null) client.player.sendMessage(dev.spectralgi.Lang.text("spectralgi.photo.queued", id, scene.sections.size()), false);
        } catch (RuntimeException e) {
            if (client.player != null) client.player.sendMessage(dev.spectralgi.Lang.text("spectralgi.photo.failed", String.valueOf(e.getMessage())), false);
        }
    }
}
