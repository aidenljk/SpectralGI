package dev.spectralgi;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;
import net.minecraft.util.Util;

/**
 * One render job: details with its error estimates, its settings (read-only while it renders), the live / final image,
 * re-render (outputs kept under a new name), duplicate, queue position, export, remove.
 */
final class JobScreen extends Screen {
    private final Screen parent;
    private final RenderQueue.Job job;
    private String notice = "";

    JobScreen(Screen parent, RenderQueue.Job job) {
        super(Text.literal(job.id));
        this.parent = parent;
        this.job = job;
    }

    @Override
    protected void init() {
        boolean busy = job.status.equals("rendering");
        int w = Math.min(220, width / 2 - 12), left = width / 2 - w - 4, right = width / 2 + 4, y = Math.max(84, height - 5 * 24 - 4);
        ButtonWidget settings = ButtonWidget.builder(Lang.text(busy ? "spectralgi.queue.settings_view" : "spectralgi.queue.settings"),
                b -> client.setScreen(new OfflineSettingsScreen(this, job, busy))).dimensions(left, y, w, 20).build();
        ButtonWidget rerender = ButtonWidget.builder(Lang.text("spectralgi.queue.rerender"), b -> { RenderQueue.rerender(job); clearAndInit(); })
                .dimensions(right, y, w, 20).build();
        ButtonWidget preview = ButtonWidget.builder(Lang.text("spectralgi.queue.preview"), b -> client.setScreen(new PreviewScreen(this, job)))
                .dimensions(left, y + 24, w, 20).build();
        ButtonWidget folder = ButtonWidget.builder(Lang.text("spectralgi.queue.open_folder"),
                b -> Util.getOperatingSystem().open(job.output().toAbsolutePath().toFile())).dimensions(right, y + 24, w, 20).build();
        ButtonWidget up = ButtonWidget.builder(Lang.text("spectralgi.queue.move_up"), b -> RenderQueue.move(job, -1)).dimensions(left, y + 48, w, 20).build();
        ButtonWidget down = ButtonWidget.builder(Lang.text("spectralgi.queue.move_down"), b -> RenderQueue.move(job, 1)).dimensions(right, y + 48, w, 20).build();
        ButtonWidget duplicate = ButtonWidget.builder(Lang.text("spectralgi.queue.duplicate"), b -> {
            RenderQueue.Job copy = RenderQueue.duplicate(job);
            client.setScreen(new JobScreen(parent, copy));
        }).dimensions(left, y + 72, w, 20).build();
        ButtonWidget export = ButtonWidget.builder(Lang.text("spectralgi.queue.export"), b -> FileDialogs.save(Lang.get("spectralgi.queue.export"),
                RenderQueue.EXPORTS.resolve(job.id + ".sgjob"), path -> {
                    if (path == null) return;
                    try {
                        java.nio.file.Path target = path.toString().endsWith(".sgjob") || path.toString().endsWith(".zip") ? path : java.nio.file.Path.of(path + ".sgjob");
                        RenderQueue.exportJob(job, target);
                        notice = Lang.get("spectralgi.queue.exported", target.toAbsolutePath().toString());
                    } catch (Exception e) {
                        notice = Lang.get("spectralgi.queue.export_failed", String.valueOf(e.getMessage()));
                    }
                })).dimensions(right, y + 72, w, 20).build();
        ButtonWidget remove = ButtonWidget.builder(Lang.text("spectralgi.queue.remove"), b -> { RenderQueue.remove(job); client.setScreen(parent); })
                .dimensions(left, y + 96, w, 20).build();
        rerender.active = remove.active = !busy;
        folder.active = java.nio.file.Files.isDirectory(job.output());
        for (ButtonWidget b : new ButtonWidget[]{settings, rerender, preview, folder, up, down, duplicate, export, remove}) addDrawableChild(b);
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.queue.back"), b -> close()).dimensions(right, y + 96, w, 20).build());
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        int x = width / 2 - Math.min(220, width / 2 - 12) - 4, room = 2 * Math.min(220, width / 2 - 12) + 8, y = 8;
        int limit = Math.max(84, height - 5 * 24 - 4) - 4;
        java.util.List<RenderQueue.Job> all = RenderQueue.jobs();
        int position = 0; for (int i = 0; i < all.size(); ++i) if (all.get(i).id.equals(job.id)) position = i + 1;
        String[] rows = {
            job.id,
            Lang.get("spectralgi.job.status2", Lang.get("spectralgi.queue.status." + job.status), job.samples, PreviewScreen.time(job.seconds),
                     PreviewScreen.progress(job).isEmpty() ? "-" : PreviewScreen.progress(job), position, all.size()),
            PreviewScreen.metrics(job),
            Lang.get("spectralgi.job.integrator", OfflineSettingsScreen.integratorLabel(job.settings),
                     Lang.get("spectralgi.devices." + job.settings.devices.name()), Lang.get("spectralgi.class." + job.settings.estimatorKey())),
            Lang.get("spectralgi.job.scene", String.valueOf(job.scene)),
            job.message.isEmpty() ? "" : job.message,
            notice,
            job.status.equals("rendering") ? Lang.get("spectralgi.job.locked") : ""};
        for (int i = 0; i < rows.length; ++i) {
            if (rows[i].isEmpty()) continue;
            for (var line : textRenderer.wrapLines(Text.literal(rows[i]), room)) {
                if (y + 9 > limit) return;
                context.drawTextWithShadow(textRenderer, line, x, y, i == 0 ? 0xFFFFFF : i == 2 ? 0xD8D8A0 : 0xB0B0B0);
                y += 10;
            }
            y += 1;
        }
    }

    @Override
    public void close() { client.setScreen(parent); }
}
