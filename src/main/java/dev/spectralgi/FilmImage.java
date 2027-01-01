package dev.spectralgi;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/**
 * A linear RGB plane, single-channel guide or premultiplied RGBA weather layer. The caller owns the
 * mutable, interleaved array. Row zero is the bottom of the image. Denoising,
 * compositing and display leave every source plane untouched. No game classes.
 */
public record FilmImage(int width, int height, int channels, float[] pixels) {
    public FilmImage {
        if (width <= 0 || height <= 0 || (long)width * height > Integer.MAX_VALUE / 16
                || (channels != 1 && channels != 3 && channels != 4) || pixels.length != width * height * channels)
            throw new IllegalArgumentException("Invalid linear film dimensions or channel count");
    }

    /** Read a SpectralGI uncompressed float RGB EXR, including negative samples. */
    public static FilmImage rgb(Path path) throws IOException { return ExrWriter.read(path, 3); }

    /**
     * Convert a final linear Rec.709 RGB image to nonnegative HDR. Preserves positive luminance and
     * in-gamut pixels, including values above one. Does not modify the signed source or apply exposure.
     */
    public FilmImage nonnegativeRgb() {
        require(3);
        float[] result = new float[pixels.length];
        LinearRgb.convert(pixels, 0, result, width * height);
        return new FilmImage(width, height, 3, result);
    }

    /** Export to a new float EXR, PFM or top-left NumPy H x W x RGB array, one row at a time. */
    public void saveRgb(Path out) throws IOException {
        require(3);
        LinearRgb.save(out, width, height, LinearRgb.image(width, height, pixels));
    }

    /** Stream a signed SpectralGI RGB EXR into a new nonnegative EXR, NPY or PFM. */
    public static void convertRgb(Path source, Path out) throws IOException {
        ExrWriter.convertRgb(source, out);
    }

    /** Read a SpectralGI premultiplied weather EXR. */
    public static FilmImage weather(Path path) throws IOException { return ExrWriter.read(path, 4); }

    /** Read the recorded water path in blocks, in the same orientation as the RGB film. */
    public static FilmImage waterPath(Path path) throws IOException { return ExrWriter.read(path, 1); }

    /** Transform the world-space normal.exr guide to match a cinema AOV. */
    public FilmImage viewNormals(float[] camera) {
        require(3);
        if (camera == null || camera.length < 12) throw new IllegalArgumentException("Missing camera basis");
        return new FilmImage(width, height, channels, NativeDenoise.cameraSpace(pixels, camera));
    }

    private void require(int n) {
        if (channels != n) throw new IllegalArgumentException("Expected " + n + " channels");
    }

    private void compatible(FilmImage plane, int n) {
        plane.require(n);
        if (width != plane.width || height != plane.height)
            throw new IllegalArgumentException("Image dimensions differ");
    }

    /** Composite the weather layer over this clean RGB film after denoising. */
    public FilmImage withWeather(FilmImage weather) {
        require(3);
        compatible(weather, 4);
        weather.validateAlpha();
        return new FilmImage(width, height, 3, WeatherLayer.blend(FloatBuffer.wrap(weather.pixels), pixels));
    }

    private void validateAlpha() {
        require(4);
        for (int i = 3; i < pixels.length; i += 4)
            if (!(pixels[i] >= 0 && pixels[i] <= 1))
                throw new IllegalArgumentException("Invalid weather alpha");
    }

    /** Reconstruct the premultiplied layer at the clean film's pixel centres.
     * Use after upscaling so the rain never enters the temporal history. */
    public FilmImage withUpscaledWeather(FilmImage weather) {
        require(3);
        if (weather.width == width && weather.height == height) return withWeather(weather);
        if (weather.width > width || weather.height > height)
            throw new IllegalArgumentException("Weather layer exceeds output dimensions");
        weather.validateAlpha();
        float[] src = weather.pixels, result = new float[pixels.length], rgba = new float[4];
        int sw = weather.width, sh = weather.height;
        for (int y = 0; y < height; ++y) {
            float v = Math.clamp((y + .5f) * sh / height - .5f, 0, sh - 1);
            int y0 = (int)v, y1 = Math.min(y0 + 1, sh - 1);
            v -= y0;
            for (int x = 0; x < width; ++x) {
                float u = Math.clamp((x + .5f) * sw / width - .5f, 0, sw - 1);
                int x0 = (int)u, x1 = Math.min(x0 + 1, sw - 1);
                u -= x0;
                for (int k = 0; k < 4; ++k) {
                    float lo = (1-u)*src[4*(sw*y0+x0)+k] + u*src[4*(sw*y0+x1)+k];
                    float hi = (1-u)*src[4*(sw*y1+x0)+k] + u*src[4*(sw*y1+x1)+k];
                    rgba[k] = (1-v)*lo + v*hi;
                }
                int i = 3*(width*y+x);
                for (int k = 0; k < 3; ++k) result[i+k] = rgba[k] + (1-rgba[3])*pixels[i+k];
            }
        }
        return new FilmImage(width, height, 3, result);
    }

    /** Denoise with the recorded sensor and the two matching guides. */
    public FilmImage denoise(FilmImage albedo, FilmImage normal, float[] camera) {
        return denoiseWith(albedo, normal, camera, null);
    }

    /** Read the matching star guide beside a raw EXR or cinema AOV when available.
     * Missing or stale guides fall back to ordinary image-space denoising. */
    public FilmImage denoise(FilmImage albedo, FilmImage normal, float[] camera, Path film) throws IOException {
        return denoiseWith(albedo, normal, camera, StarGuide.read(film, this));
    }

    private FilmImage denoiseWith(FilmImage albedo, FilmImage normal, float[] camera, StarGuide stars) {
        require(3);
        compatible(albedo, 3);
        compatible(normal, 3);
        NativeBridge.loadProcessing();
        return new FilmImage(width, height, 3,
                RenderQueue.denoise(width, height, pixels, albedo.pixels, normal.pixels, camera, stars));
    }

    /** Display the RGB film through exposure, optional light look, pack and display transform. */
    public BufferedImage develop(float exposure, float[] camera, boolean look) {
        return develop(exposure, camera, look, null);
    }

    /** Supply a matching water-path plane for post programs. A null guide evaluates to -1. */
    public BufferedImage develop(float exposure, float[] camera, boolean look, FilmImage water) {
        require(3);
        if (water != null) compatible(water, 1);
        if (!Float.isFinite(exposure) || exposure < 0) throw new IllegalArgumentException("Invalid exposure");
        NativeBridge.loadProcessing();
        float[] display = Look.develop(pixels, width, height, exposure, camera, look, water == null ? null : water.pixels);
        return RenderQueue.encodeImage(width, height, display, 1);
    }

    /** Write a new PNG. Fails if the destination already exists. */
    public void savePng(Path out, float exposure, float[] camera, boolean look) throws IOException {
        BufferedImage result = develop(exposure, camera, look);
        RenderIO.create(out, stream -> {
            if (!ImageIO.write(result, "png", stream)) throw new IOException("PNG writer unavailable");
        });
    }
}
