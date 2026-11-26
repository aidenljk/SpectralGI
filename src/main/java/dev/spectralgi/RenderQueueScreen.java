package dev.spectralgi;

import java.util.List;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;

/**
 * Render queue: one two-line row per job (full name, then status), scrolling with the mouse wheel; click a job to
 * open it (settings, re-render, duplicate). Works on the title screen.
 */
final class RenderQueueScreen extends Screen {
    private static final int ROW = 26, TOP = 32;
    private final Screen parent;
    private double scroll;

    RenderQueueScreen(Screen parent) {
        super(Lang.text("spectralgi.queue.title"));
        this.parent = parent;
    }

    private int rowWidth() { return Math.min(width - 24, 560); }
    private int listBottom() { return height - 40; }

    @Override
    protected void init() {
        int column = Math.max(90, Math.min(150, (width - 24) / 3 - 4)), y = height - 30, x = width / 2 - (3 * column + 8) / 2;
        addDrawableChild(ButtonWidget.builder(Lang.text(RenderQueue.running() ? "spectralgi.queue.stop" : "spectralgi.queue.start"), b -> {
            if (RenderQueue.running()) RenderQueue.stop(); else RenderQueue.start();
            clearAndInit();
        }).dimensions(x, y, column, 20).build());
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.queue.defaults"),
                b -> client.setScreen(new OfflineSettingsScreen(this, (RenderQueue.Job)null))).dimensions(x + column + 4, y, column, 20).build());
        addDrawableChild(ButtonWidget.builder(ScreenTexts.DONE, b -> close()).dimensions(x + 2 * (column + 4), y, column, 20).build());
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
            context.drawTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(job.id, room)), left + 4, y + 3, 0xFFFFFF);
            String status = Lang.get("spectralgi.queue.status." + job.status) + "  ·  " + Lang.get("spectralgi.integrator." + job.settings.integrator.name())
                    + "  ·  " + job.samples + " spp" + (job.progress > 0 ? String.format("  ·  %.0f%%", job.progress * 100) : "")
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
