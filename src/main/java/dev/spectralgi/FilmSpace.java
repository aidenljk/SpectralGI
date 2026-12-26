package dev.spectralgi;

import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Temporary coordinates for non-negative neural filters. Apply to colour and colour guides,
 * never to normals, motion, alpha or the saved film. Each temporal history belongs to one space.
 */
public enum FilmSpace {
    RGB, OBSERVER, SENSOR;

    /** A programmed detector may return any non-negative XYZ. A post stage can observe signed RGB. */
    public static FilmSpace spectral(float[] camera) {
        return camera != null && GraphicsProgram.embedded(camera).stages().contains(GraphicsProgram.Stage.SENSOR)
                ? SENSOR : OBSERVER;
    }

    /** Choose once per frame for OptiX temporal denoising. Average each 8x8 patch before testing
     *  for negative channels: noisy individual wavelengths can be negative even in a neutral scene.
     *  Once spectral reconstruction is needed, keep it to the end of the shot. */
    public static FilmSpace temporal(float[] camera, float[] beauty, int w, int h, FilmSpace previous) {
        var program = camera == null ? GraphicsProgram.EMPTY : GraphicsProgram.embedded(camera);
        if (program.stages().contains(GraphicsProgram.Stage.SENSOR)) return SENSOR;
        if (previous == OBSERVER || program.stages().contains(GraphicsProgram.Stage.POST)) return OBSERVER;
        if (w <= 0 || h <= 0 || (long)w*h > beauty.length/3) throw new IllegalArgumentException("Short cinema frame");
        int affected = 0;
        for (int y = 0; y < h; y += 8) for (int x = 0; x < w; x += 8) {
            int nx = Math.min(w - x, 8), ny = Math.min(h - y, 8);
            double r = 0, g = 0, b = 0;
            for (int j = 0; j < ny; ++j) {
                int off = 3*((y+j)*w+x);
                for (int p = off; p < off + 3*nx; p += 3) {
                    r += beauty[p]; g += beauty[p+1]; b += beauty[p+2];
                }
            }
            double loss = Math.max(0,-r) + Math.max(0,-g) + Math.max(0,-b);
            if (loss > .02 * Math.max(1e-12, r + g + b + loss)) affected += nx * ny;
            if (affected > .01 * w * h) return OBSERVER;
        }
        return RGB;
    }

    /** In-place on the remaining direct, native-order RGB/RGBA floats. Positions are unchanged. */
    public void encode(ByteBuffer pixels, int channels) { transform(pixels, channels, false); }

    public void decode(ByteBuffer pixels, int channels) { transform(pixels, channels, true); }

    private void transform(ByteBuffer pixels, int channels, boolean inverse) {
        if ((channels != 3 && channels != 4) || !pixels.isDirect() || pixels.isReadOnly()
                || pixels.order() != ByteOrder.nativeOrder() || pixels.remaining() % (4 * channels) != 0
                || pixels.alignmentOffset(pixels.position(), Float.BYTES) != 0)
            throw new IllegalArgumentException("Expected a writable, aligned direct RGB or RGBA buffer");
        if (this != RGB && pixels.hasRemaining())
            NativeBridge.filmTransform(pixels.slice(), channels, this == SENSOR, inverse);
    }
}
