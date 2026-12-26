package dev.spectralgi;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Path;

import static dev.spectralgi.RenderQueue.*;

/** The same live film for a queue screen and a headless contact sheet.
 * Filter in linear light before applying the camera's display transform.
 * Denoising, precipitation and the final image stay with FilmOutput. */
record FilmPreview(int width, int height, float[] rgb) {
    static FilmPreview from(FloatBuffer sum, int w, int h, float exposure, boolean look, float[] camera) {
        double scale = Math.min(1, Math.min(480.0 / w, 270.0 / h));
        int pw = Math.max(1, (int)Math.round(w * scale)), ph = Math.max(1, (int)Math.round(h * scale));
        float[] small = new float[3 * pw * ph];
        // Exact pixel-box intersections, in units of 1/pw and 1/ph.
        // Even a partial source pixel at the top or right edge contributes.
        // One destination pixel always has area w*h in these units.
        double invArea = 1.0 / ((double)w * h);
        for (int y = 0; y < ph; ++y) for (int x = 0; x < pw; ++x) {
            int x0 = x * w, x1 = x0 + w, y0 = y * h, y1 = y0 + h;
            double r = 0, g = 0, b = 0;
            for (int sy = y0 / ph; sy * ph < y1; ++sy) {
                int dy = Math.min(y1, (sy + 1) * ph) - Math.max(y0, sy * ph);
                for (int sx = x0 / pw; sx * pw < x1; ++sx) {
                    int dx = Math.min(x1, (sx + 1) * pw) - Math.max(x0, sx * pw);
                    int i = 4 * (sy * w + sx);
                    double weight = (double)(dx * dy) / Math.max(1f, sum.get(i + 3));
                    r += sum.get(i) * weight;
                    g += sum.get(i + 1) * weight;
                    b += sum.get(i + 2) * weight;
                }
            }
            int i = 3 * (y * pw + x);
            small[i] = (float)(r * invArea);
            small[i + 1] = (float)(g * invArea);
            small[i + 2] = (float)(b * invArea);
        }
        return new FilmPreview(pw, ph, displayLinear(small, pw, ph, exposure, look, camera));
    }

    Preview screen(long version) {
        int[] out = new int[width * height];
        for (int y = 0; y < height; ++y) for (int x = 0; x < width; ++x) {
            int i = 3 * ((height - 1 - y) * width + x);
            out[y * width + x] = 0xff000000 | display(rgb[i + 2], 1f) << 16 |
                    display(rgb[i + 1], 1f) << 8 | display(rgb[i], 1f);
        }
        return new Preview(width, height, out, version);
    }

    Path publish(Path dir) throws IOException {
        Path path = dir.resolve("preview.png");
        writePng(path, width, height, rgb, 1f);
        return path;
    }
}
