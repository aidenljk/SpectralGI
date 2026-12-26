package dev.spectralgi;

import java.util.List;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;

/**
 * Render queue: one two-line row per job (full name, then status with the error estimates), scrolling with the mouse
 * wheel; the arrows at the right of a row move the job up / down (the worker renders the first pending job); click a
 * job to open it (settings, image, re-render, duplicate, export). Import adds an exported job. Works on the title screen.
 */
final class RenderQueueScreen extends Screen {
    private static final int ROW = 26, TOP = 32;
    private final Screen parent;
    private double scroll;
    private String notice = "";
    /** Arrow boxes at the right end of a row (x of the up arrow; the down arrow follows). */
    private int arrowsX() { return width / 2 + rowWidth() / 2 - 30; }

    RenderQueueScreen(Screen parent) {
        super(Lang.text("spectralgi.queue.title"));
        this.parent = parent;
        GraphicsBridge.loadIntegrators();
    }

    private int rowWidth() { return Math.min(width - 24, 560); }
    private int listBottom() { return height - 40; }

    @Override
    protected void init() {
        int column = Math.max(80, Math.min(140, (width - 24) / 4 - 4)), y = height - 30, x = width / 2 - (4 * column + 12) / 2;
        addDrawableChild(ButtonWidget.builder(Lang.text(RenderQueue.running() ? "spectralgi.queue.stop" : "spectralgi.queue.start"), b -> {
            if (RenderQueue.running()) RenderQueue.stop(); else RenderQueue.start();
            clearAndInit();
        }).dimensions(x, y, column, 20).build());
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.queue.defaults"),
                b -> client.setScreen(new OfflineSettingsScreen(this, (RenderQueue.Job)null))).dimensions(x + column + 4, y, column, 20).build());
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.queue.import"), b -> FileDialogs.open(Lang.get("spectralgi.queue.import"),
                RenderQueue.EXPORTS, path -> {
                    if (path == null) return;
                    try { RenderQueue.importJob(path); notice = Lang.get("spectralgi.queue.imported", path.getFileName().toString()); }
                    catch (Exception e) { notice = Lang.get("spectralgi.queue.import_failed", String.valueOf(e.getMessage())); }
                })).dimensions(x + 2 * (column + 4), y, column, 20).build());
        addDrawableChild(ButtonWidget.builder(ScreenTexts.DONE, b -> close()).dimensions(x + 3 * (column + 4), y, column, 20).build());
    }

    private int jobAt(double mx, double my, int count) {
        int left = width / 2 - rowWidth() / 2;
        if (mx < left || mx > left + rowWidth() || my < TOP || my >= listBottom()) return -1;
        int i = (int)((my - TOP + scroll) / ROW);
        return i >= 0 && i < count ? i : -1;
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (super.mouseClicked(mx, my, button)) return true;
        List<RenderQueue.Job> jobs = RenderQueue.jobs();
        int i = jobAt(mx, my, jobs.size());
        if (i < 0) return false;
        int rowY = TOP + i * ROW - (int)scroll;
        if (my < rowY + 13 && mx >= arrowsX() && mx < arrowsX() + 28) {          // the arrows: move, do not open
            RenderQueue.move(jobs.get(i), mx < arrowsX() + 14 ? -1 : 1);
            return true;
        }
        client.setScreen(new JobScreen(this, jobs.get(i)));
        return true;
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        int max = Math.max(0, RenderQueue.jobs().size() * ROW - (listBottom() - TOP));
        scroll = Math.clamp(scroll - vertical * ROW, 0, max);
        return true;
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, 12, 0xFFFFFF);
        if (!notice.isEmpty()) context.drawCenteredTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(notice, width - 20)), width / 2, height - 42, 0xD8D8A0);
        List<RenderQueue.Job> jobs = RenderQueue.jobs();
        if (jobs.isEmpty()) { context.drawCenteredTextWithShadow(textRenderer, Lang.text("spectralgi.queue.empty"), width / 2, 60, 0xA0A0A0); return; }
        int max = Math.max(0, jobs.size() * ROW - (listBottom() - TOP));
        scroll = Math.clamp(scroll, 0, max);
        int left = width / 2 - rowWidth() / 2, room = rowWidth() - 8, hovered = jobAt(mouseX, mouseY, jobs.size());
        context.enableScissor(left, TOP, left + rowWidth(), listBottom());
        for (int i = 0; i < jobs.size(); ++i) {
            int y = TOP + i * ROW - (int)scroll;
            if (y + ROW < TOP || y > listBottom()) continue;
            RenderQueue.Job job = jobs.get(i);
            context.fill(left, y, left + rowWidth(), y + ROW - 2, i == hovered ? 0x50FFFFFF : 0x30000000);
            context.drawTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth((i + 1) + ". " + job.id, room - 34)), left + 4, y + 3, 0xFFFFFF);
            boolean hit = i == hovered && mouseY < y + 13;
            boolean overUp = hit && mouseX >= arrowsX() && mouseX < arrowsX() + 14, overDown = hit && mouseX >= arrowsX() + 14 && mouseX < arrowsX() + 28;
            context.fill(arrowsX(), y + 1, arrowsX() + 13, y + 12, overUp ? 0x90FFFFFF : 0x40FFFFFF);
            context.fill(arrowsX() + 14, y + 1, arrowsX() + 27, y + 12, overDown ? 0x90FFFFFF : 0x40FFFFFF);
            context.drawCenteredTextWithShadow(textRenderer, Text.literal("▲"), arrowsX() + 7, y + 3, i > 0 ? 0xFFFFFF : 0x606060);
            context.drawCenteredTextWithShadow(textRenderer, Text.literal("▼"), arrowsX() + 21, y + 3, i < jobs.size() - 1 ? 0xFFFFFF : 0x606060);
            String metrics = job.noise >= 0 ? "  ·  " + Lang.get("spectralgi.queue.row_metrics", String.format("%.4f", job.noise),
                    job.relMse >= 0 ? String.format("%.2g", job.relMse) : "-") : "";
            String status = Lang.get("spectralgi.queue.status." + job.status) + "  ·  " + OfflineSettingsScreen.integratorLabel(job.settings)
                    + "  ·  " + job.samples + " spp" + (PreviewScreen.progress(job).isEmpty() ? "" : "  ·  " + PreviewScreen.progress(job)) + metrics
                    + "  ·  " + Lang.get("spectralgi.class." + job.settings.estimatorKey()) + (job.message.isEmpty() ? "" : "  ·  " + job.message);
            context.drawTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(status, room)), left + 4, y + 14, 0xA0A0A0);
        }
        context.disableScissor();
        if (max > 0) {      // scroll bar
            int h = listBottom() - TOP, bar = Math.max(12, h * h / (jobs.size() * ROW)), by = TOP + (int)((h - bar) * scroll / max);
            context.fill(left + rowWidth() + 2, by, left + rowWidth() + 5, by + bar, 0xA0FFFFFF);
        }
    }

    @Override
    public void close() { client.setScreen(parent); }
}
