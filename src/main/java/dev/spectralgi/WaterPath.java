package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayScene;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Optional, single-channel geometry guide. Never used to reweight path samples. */
final class WaterPath {
    private WaterPath() {}

    static boolean requested(float[] camera) {
        return camera != null && camera.length > Environment.FLOATS
                && GraphicsProgram.embedded(camera).readsWaterPath();
    }

    static float[] capture(int w, int h, float[] camera, RayScene rays) throws IOException {
        if (!requested(camera)) return null;
        FloatBuffer distances;
        if (rays == null) {
            ByteBuffer data = ByteBuffer.allocateDirect(RenderIO.bytes(w, h, Float.BYTES)).order(ByteOrder.nativeOrder());
            NativeBridge.offlineWaterPath(w, h, data);
            distances = data.asFloatBuffer();
        } else {
            distances = rays.waterPath(w, h);
        }
        float[] result = new float[w * h];
        distances.get(result);
        return result;
    }

    /** Keep foreground shorelines dry when display and capture resolutions differ. */
    static float[] resample(FilmImage source, int width, int height) {
        if (source == null) return null;
        int sw = source.width(), sh = source.height();
        if (source.channels() != 1 || width < sw || height < sh || (long)width * height > Integer.MAX_VALUE / 3)
            throw new IllegalArgumentException("Invalid water path plane or dimensions");
        if (sw == width && sh == height) return source.pixels();
        float[] result = new float[width * height];
        for (int y = 0; y < height; y++) {
            int sy = (int)((y * 2L + 1) * sh / (height * 2L));
            for (int x = 0; x < width; x++) {
                int sx = (int)((x * 2L + 1) * sw / (width * 2L));
                result[y * width + x] = source.pixels()[sy * sw + sx];
            }
        }
        return result;
    }
}
