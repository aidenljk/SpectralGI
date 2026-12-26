package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.RayScene;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Path;

/** The shutter layer is deterministic, independent of denoiser, tile order and transport estimator. */
final class WeatherLayer {
    private WeatherLayer() {}

    static final int AIRBORNE = 16;
    static final int MOVING = 4 | 8 | AIRBORNE | 512; // waves, wet glass, falling rain or snow, spray

    static int features(float[] camera) {
        return camera.length > 47 ? (int)camera[32] & MOVING : 0;
    }

    static boolean requested(float[] c) {
        if ((features(c) & AIRBORNE) == 0 || c[19] > .5f || c[47] <= 0) return false;
        if (Environment.hasPrecipitationField(c) ? c[25] <= 0 : c[35] == 0) return false;
        float ceiling = ((int)c[32] & 2) != 0 ? c[41] - 28*c[25] : 320;
        return c[1] <= ceiling + 20;
    }

    static FloatBuffer capture(int w, int h, float[] camera, RayScene rays) throws IOException {
        if (!requested(camera)) return null;
        if (rays != null) return rays.precipitation(w, h);
        ByteBuffer bytes = ByteBuffer.allocateDirect(RenderIO.bytes(w, h, 16)).order(ByteOrder.nativeOrder());
        return NativeBridge.offlinePrecipitation(bytes) ? bytes.asFloatBuffer() : null;
    }

    /** Keep beauty, sample moments, and temporal history clean. Only the delivered image gets the shutter layer. */
    static float[] develop(Path directory, String prefix, int w, int h, float[] camera,
                           float[] background, RayScene rays) throws IOException {
        FloatBuffer layer = capture(w, h, camera, rays);
        if (layer == null) return background;
        if (directory != null) ExrWriter.writeRgba(directory.resolve(prefix + "weather.exr"), w, h, layer);
        float[] composite = blend(layer, background);
        if (directory != null) ExrWriter.write(directory.resolve(prefix + "composite.exr"), w, h, composite);
        return composite;
    }

    static float[] blend(FloatBuffer layer, float[] background) {
        int n = background.length / 3;
        if (n * 3 != background.length || layer.remaining() != n * 4) throw new IllegalArgumentException("Weather film size");
        float[] out = new float[background.length];
        for (int i = 0; i < n; ++i) {
            int p = layer.position() + i * 4;
            float t = 1 - layer.get(p + 3);
            for (int k = 0; k < 3; ++k) out[3*i+k] = t * background[3*i+k] + layer.get(p+k);
        }
        return out;
    }
}
