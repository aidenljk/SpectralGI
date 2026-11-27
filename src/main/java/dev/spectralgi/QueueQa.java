package dev.spectralgi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;

/**
 * QA of the render-queue screens from the title screen (-Menu -Dspectralgi.qaQueueUi=true, a throw-away game copy):
 * queue list, reorder, job screen, preview, read-only settings, export + import, then a short live render (preview
 * and read-only settings of the running job), screenshots to -Dspectralgi.qaDir (default qa-queue), log lines
 * "QA queue: ...", then quits.
 */
public final class QueueQa {
    private QueueQa() {}
    private static boolean started;

    public static synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(QueueQa::run, "SpectralGI QA queue");
        t.setDaemon(true);
        t.start();
    }

    private static void step(Runnable r) {
        MinecraftClient c = MinecraftClient.getInstance();
        java.util.concurrent.CompletableFuture<Void> done = new java.util.concurrent.CompletableFuture<>();
        c.execute(() -> { try { r.run(); done.complete(null); } catch (Throwable e) { done.completeExceptionally(e); } });
        try { done.get(); } catch (Exception e) { SpectralClient.LOG.warn("QA queue: step failed", e); }
    }
    private static void pause(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }
    private static void shot(String name) {
        Path dir = Path.of(System.getProperty("spectralgi.qaDir", "qa-queue"));
        step(() -> {
            try {
                Files.createDirectories(dir);
                MinecraftClient c = MinecraftClient.getInstance();
                try (NativeImage image = ScreenshotRecorder.takeScreenshot(c.getFramebuffer())) { image.writeTo(dir.resolve(name + ".png")); }
                SpectralClient.LOG.info("QA queue: screenshot {} ({})", name, c.currentScreen == null ? "none" : c.currentScreen.getClass().getSimpleName());
            } catch (Exception e) { SpectralClient.LOG.warn("QA queue: screenshot failed", e); }
        });
    }
    private static void log(String f, Object... a) { SpectralClient.LOG.info("QA queue: " + f, a); }

    private static void run() {
        MinecraftClient c = MinecraftClient.getInstance();
        pause(4000);
        Screen[] title = new Screen[1];
        step(() -> title[0] = c.currentScreen);
        List<RenderQueue.Job> jobs = RenderQueue.jobs();
        log("{} jobs: {}", jobs.size(), jobs.stream().map(j -> j.order + ":" + j.id + ":" + j.status).toList());
        if (jobs.isEmpty()) { step(c::scheduleStop); return; }
        step(() -> c.setScreen(new RenderQueueScreen(title[0])));
        pause(1500); shot("1-queue");
        if (jobs.size() >= 2) {
            RenderQueue.move(jobs.get(1), -1);
            log("moved {} up -> {}", jobs.get(1).id, RenderQueue.jobs().stream().map(j -> j.order + ":" + j.id).toList());
            pause(800); shot("2-moved");
            RenderQueue.move(jobs.get(1), 1);              // back
        }
        RenderQueue.Job first = RenderQueue.jobs().get(0);
        Screen queue = c.currentScreen;
        step(() -> c.setScreen(new JobScreen(queue, first)));
        pause(1200); shot("3-job");
        step(() -> c.setScreen(new PreviewScreen(c.currentScreen, first)));
        pause(1500); shot("4-preview");
        step(() -> c.setScreen(new OfflineSettingsScreen(c.currentScreen, first, true)));
        pause(1200); shot("5-settings-readonly");
        step(() -> {
            List<net.minecraft.client.gui.widget.ButtonWidget> buttons = new java.util.ArrayList<>();
            for (var child : c.currentScreen.children()) collect(child, buttons);
            long active = buttons.stream().filter(b -> b.active).count();
            log("read-only settings: {} buttons, {} active ({})", buttons.size(), active,
                    buttons.stream().filter(b -> b.active).map(b -> b.getMessage().getString()).toList());
        });
        // export + import (no dialog: the files directly)
        RenderQueue.Job imported = null;
        try {
            Path file = RenderQueue.EXPORTS.resolve("qa-export.sgjob");
            RenderQueue.exportJob(first, file);
            log("exported {} ({} bytes)", file, Files.size(file));
            imported = RenderQueue.importJob(file);
            log("imported as {} scene {} ({} bytes) samples {} order {}", imported.id, imported.scene,
                    Files.isRegularFile(imported.scene) ? Files.size(imported.scene) : -1, imported.settings.samples, imported.order);
        } catch (Exception e) { SpectralClient.LOG.warn("QA queue: export/import failed", e); }
        // a short live render of the imported job: preview and read-only settings while it runs
        if (imported != null) {
            RenderQueue.Job live = imported;
            for (RenderQueue.Job j : RenderQueue.jobs()) if (j != live && j.status.equals("pending")) { j.status = "done"; }   // only this one
            live.settings.samples = 0; live.settings.timeLimit = 25; live.settings.noiseThreshold = 0;
            RenderQueue.save(live);
            RenderQueue.start();
            pause(9000);
            step(() -> c.setScreen(new PreviewScreen(title[0], live)));
            pause(2500); shot("6-live-preview");
            log("live: status {} samples {} noise {} relMSE {} MAPE {} RMSE {} progress {} preview {}", live.status, live.samples, live.noise, live.relMse,
                    live.mape, live.rmse, live.progress, live.preview == null ? "none" : live.preview.w() + "x" + live.preview.h());
            step(() -> c.setScreen(new JobScreen(title[0], live)));
            pause(1200); shot("7-live-job");
            step(() -> c.setScreen(new OfflineSettingsScreen(c.currentScreen, live, true)));
            pause(1200); shot("8-live-settings-readonly");
            for (int i = 0; i < 40 && RenderQueue.running(); ++i) pause(1000);
            log("after: status {} samples {} noise {} relMSE {} seconds {}", live.status, live.samples, live.noise, live.relMse, live.seconds);
            step(() -> c.setScreen(new PreviewScreen(title[0], live)));
            pause(2000); shot("9-final-preview");
        }
        step(c::scheduleStop);
    }

    private static void collect(net.minecraft.client.gui.Element e, List<net.minecraft.client.gui.widget.ButtonWidget> out) {
        if (e instanceof net.minecraft.client.gui.widget.ButtonWidget b) { out.add(b); return; }
        if (e instanceof net.minecraft.client.gui.ParentElement p) for (var ch : p.children()) collect(ch, out);
    }
}
