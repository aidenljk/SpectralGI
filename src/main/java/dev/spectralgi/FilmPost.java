package dev.spectralgi;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/** One resolved shader look for a photo or an entire take. No game or GL classes in the queue. */
record FilmPost(String name, String key, Filter filter) {
    /** Select once, before exposing the first sample, even if the UI changes during a render. */
    @FunctionalInterface interface Selector {
        FilmPost select(String request) throws IOException;
    }

    /** Linear, exposed bottom-up RGB and first-hit depth in blocks. Returns top-down sRGB pixels. */
    @FunctionalInterface interface Filter {
        int[] render(int w, int h, float[] rgb, float[] depth, float[] camera) throws IOException;
    }

    static final FilmPost NONE = new FilmPost("none", "", null);

    FilmPost {
        Objects.requireNonNull(name);
        if (key.isEmpty() != (filter == null)) throw new IllegalArgumentException("Missing offline shader identity");
    }

    static FilmPost select(OfflineSettings settings) throws IOException {
        var selector = RenderQueue.postHook;
        return !settings.png || settings.shaderPack.isEmpty() || selector == null
                ? NONE : selector.select(settings.shaderPack);
    }

    boolean enabled() { return filter != null; }

    /** Only the draw and readback need the game thread. Publish the PNG on the queue worker
     * before recording a frame receipt, waking a follower or reporting a completed job. */
    void write(Path path, int w, int h, float[] rgb, float[] depth, float[] camera) throws IOException {
        if (!enabled()) return;
        int[] pixels = filter.render(w, h, rgb, depth, camera);
        if (pixels == null || pixels.length != (long) w * h)
            throw new IOException("Incomplete post-process frame from " + name);
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, w, h, pixels, 0, w);
        RenderQueue.writePng(path, image);
    }
}
