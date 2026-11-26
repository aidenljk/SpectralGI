package dev.spectralgi;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;
import net.minecraft.util.Util;

/** One render job: details, its own settings, re-render (outputs kept under a new name), duplicate, remove. */
final class JobScreen extends Screen {
    private final Screen parent;
    private final RenderQueue.Job job;

    JobScreen(Screen parent, RenderQueue.Job job) {
        super(Text.literal(job.id));
        this.parent = parent;
        this.job = job;
    }

    @Override
    protected void init() {
        boolean busy = job.status.equals("rendering");
        int w = Math.min(220, width / 2 - 12), left = width / 2 - w - 4, right = width / 2 + 4, y = Math.max(96, height / 2 - 30);
        ButtonWidget settings = ButtonWidget.builder(Lang.text("spectralgi.queue.settings"), b -> client.setScreen(new OfflineSettingsScreen(this, job)))
                .dimensions(left, y, w, 20).build();
        ButtonWidget rerender = ButtonWidget.builder(Lang.text("spectralgi.queue.rerender"), b -> { RenderQueue.rerender(job); clearAndInit(); })
                .dimensions(right, y, w, 20).build();
        ButtonWidget duplicate = ButtonWidget.builder(Lang.text("spectralgi.queue.duplicate"), b -> {
            RenderQueue.Job copy = RenderQueue.duplicate(job);
            client.setScreen(new JobScreen(parent, copy));
        }).dimensions(left, y + 24, w, 20).build();
        ButtonWidget folder = ButtonWidget.builder(Lang.text("spectralgi.queue.open_folder"),
                b -> Util.getOperatingSystem().open(job.output().toAbsolutePath().toFile())).dimensions(right, y + 24, w, 20).build();
        ButtonWidget remove = ButtonWidget.builder(Lang.text("spectralgi.queue.remove"), b -> { RenderQueue.remove(job); client.setScreen(parent); })
                .dimensions(left, y + 48, w, 20).build();
        settings.active = rerender.active = remove.active = !busy;
        folder.active = java.nio.file.Files.isDirectory(job.output());
        addDrawableChild(settings); addDrawableChild(rerender); addDrawableChild(duplicate); addDrawableChild(folder); addDrawableChild(remove);
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.queue.back"), b -> close()).dimensions(right, y + 48, w, 20).build());
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        int x = width / 2 - Math.min(220, width / 2 - 12) - 4, room = 2 * Math.min(220, width / 2 - 12) + 8, y = 14;
        String[] rows = {
            job.id,
            Lang.get("spectralgi.job.status", Lang.get("spectralgi.queue.status." + job.status), job.samples, String.format("%.0f%%", job.progress * 100)),
            Lang.get("spectralgi.job.integrator", Lang.get("spectralgi.integrator." + job.settings.integrator.name()),
                     Lang.get("spectralgi.devices." + job.settings.devices.name()), Lang.get("spectralgi.class." + job.settings.estimatorKey())),
            Lang.get("spectralgi.job.scene", String.valueOf(job.scene)),
            Lang.get("spectralgi.job.output", job.output().toString()),
            job.message.isEmpty() ? "" : job.message,
            job.status.equals("rendering") ? Lang.get("spectralgi.job.locked") : ""};
        for (int i = 0; i < rows.length; ++i) {
            if (rows[i].isEmpty()) continue;
            for (var line : textRenderer.wrapLines(Text.literal(rows[i]), room)) {
                context.drawTextWithShadow(textRenderer, line, x, y, i == 0 ? 0xFFFFFF : 0xB0B0B0);
                y += 10;
            }
            y += 2;
        }
    }

    @Override
    public void close() { client.setScreen(parent); }
}
