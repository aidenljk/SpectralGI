package dev.spectralgi;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

/**
 * The image of a job: live while it renders (RenderQueue.Preview, refreshed every 2 s by the worker), the final PNG
 * once it is done; with its sample count, time and error estimates (noise, relMSE, MAPE, RMSE: from the estimator's
 * own variance, see RenderQueue.Metrics).
 */
final class PreviewScreen extends Screen {
    private static final Identifier TEXTURE = Identifier.of("spectralgi", "queue_preview");
    private final Screen parent;
    private final RenderQueue.Job job;
    private NativeImageBackedTexture texture;
    private int tw, th;
    private long version = Long.MIN_VALUE;
    private CompletableFuture<RenderQueue.Preview> pending;
    private boolean triedFile;
    private String note = "";

    PreviewScreen(Screen parent, RenderQueue.Job job) {
        super(Text.literal(job.id));
        this.parent = parent;
        this.job = job;
    }

    @Override
    protected void init() {
        addDrawableChild(ButtonWidget.builder(Lang.text("spectralgi.queue.back"), b -> close()).dimensions(width / 2 - 75, height - 26, 150, 20).build());
    }

    private void upload(int w, int h, int[] abgr) {
        if (texture == null || tw != w || th != h) {
            if (texture != null) client.getTextureManager().destroyTexture(TEXTURE);
            texture = new NativeImageBackedTexture(new NativeImage(NativeImage.Format.RGBA, w, h, false));
            client.getTextureManager().registerTexture(TEXTURE, texture);
            tw = w; th = h;
        }
        NativeImage image = texture.getImage();
        if (image == null) return;
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) image.setColor(x, y, abgr[y * w + x]);
        texture.upload();
    }

    /** Decode once, off the render thread. Bound both portrait and landscape previews. */
    private static RenderQueue.Preview decode(Path file) {
        try (var input = ImageIO.createImageInputStream(file.toFile())) {
            if (input == null) throw new IOException("Cannot open " + file);
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Invalid image " + file);
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int longest = Math.max(reader.getWidth(0), reader.getHeight(0));
                int step = Math.max(1, (longest + 1279) / 1280);
                var param = reader.getDefaultReadParam();
                param.setSourceSubsampling(step, step, 0, 0);
                BufferedImage image = reader.read(0, param);
                int w = image.getWidth(), h = image.getHeight();
                int[] abgr = image.getRGB(0, 0, w, h, null, 0, w);
                for (int i = 0; i < abgr.length; i++) {
                    int c = abgr[i];
                    abgr[i] = 0xFF000000 | (c & 255) << 16 | (c & 0xff00) | (c >>> 16 & 255);
                }
                return new RenderQueue.Preview(w, h, abgr, 0);
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new CompletionException(e);
        }
    }

    private void refresh() {
        boolean rendering = job.status.equals("rendering");
        RenderQueue.Preview p = job.preview;
        if (p != null || rendering) {
            triedFile = false;
            pending = null;
            if (p != null && p.version() != version) {
                upload(p.w(), p.h(), p.abgr());
                version = p.version();
                note = "";
            } else if (p == null) note = Lang.get("spectralgi.preview.waiting");
            return;
        }
        if (!triedFile) {
            triedFile = true;
            Path png = job.output().resolve("final.png");
            if (!Files.isRegularFile(png)) { note = Lang.get("spectralgi.preview.none"); return; }
            note = Lang.get("spectralgi.preview.waiting");
            pending = CompletableFuture.supplyAsync(() -> decode(png));
        }
        if (pending != null && pending.isDone()) {
            try {
                var decoded = pending.join();
                upload(decoded.w(), decoded.h(), decoded.abgr());
                note = Lang.get("spectralgi.preview.final");
            } catch (CompletionException e) {
                note = String.valueOf(e.getCause().getMessage());
            } finally {
                pending = null;
            }
        }
    }

    static String metrics(RenderQueue.Job job) {
        if (job.noise < 0 && job.relMse < 0) return Lang.get("spectralgi.preview.no_metrics");
        return Lang.get("spectralgi.preview.metrics", fmt(job.noise, "%.4f"), job.relMse >= 0 ? String.format("%.3g", job.relMse) : "-",
                pct(job.mape), pct(job.rmse));
    }
    private static String fmt(double v, String f) { return v >= 0 ? String.format(f, v) : "-"; }
    private static String pct(double v) { return v >= 0 ? String.format("%.2f%%", 100 * v) : "-"; }
    static String time(double seconds) {
        if (seconds < 0) return "-";
        long s = Math.round(seconds);
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format("%d:%02d", s / 60, s % 60);
    }
    static String progress(RenderQueue.Job job) {
        if (job.progress <= 0) return "";
        return (job.progressEstimated ? "≈" : "") + String.format("%.0f%%", job.progress * 100);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        refresh();
        int top = 30, bottom = height - 32;
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(job.id, width - 20)), width / 2, 6, 0xFFFFFF);
        String line = Lang.get("spectralgi.queue.status." + job.status) + "  ·  " + job.samples + " " + Lang.get("spectralgi.preview.iterations")
                + "  ·  " + time(job.seconds) + (progress(job).isEmpty() ? "" : "  ·  " + progress(job));
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(line, width - 20)), width / 2, 16, 0xB0B0B0);
        if (texture != null) {
            int maxW = width - 20, maxH = bottom - top - 12;
            float scale = Math.min(maxW / (float)tw, maxH / (float)th);
            int dw = Math.max(1, Math.round(tw * scale)), dh = Math.max(1, Math.round(th * scale)), x = (width - dw) / 2;
            context.drawTexture(TEXTURE, x, top, dw, dh, 0, 0, tw, th, tw, th);
        } else if (!note.isEmpty()) {
            context.drawCenteredTextWithShadow(textRenderer, Text.literal(note), width / 2, (top + bottom) / 2, 0xA0A0A0);
        }
        String m = metrics(job) + (texture != null && !note.isEmpty() ? "  ·  " + note : "");
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(textRenderer.trimToWidth(m, width - 20)), width / 2, bottom - 10, 0xD0D0D0);
    }

    @Override
    public void removed() {
        pending = null;
        triedFile = false;
        version = Long.MIN_VALUE;
        if (texture != null) { client.getTextureManager().destroyTexture(TEXTURE); texture = null; }
    }

    @Override
    public boolean shouldPause() { return false; }

    @Override
    public void close() { client.setScreen(parent); }
}
