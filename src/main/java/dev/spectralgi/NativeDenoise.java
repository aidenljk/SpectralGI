package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** OptiX temporal AOV denoising of cinema frames (flow from the previous camera, previous denoised frame). */
final class NativeDenoise {
    private NativeDenoise() {}

    static float[] temporal(int w, int h, float[] color, float[] albedo, float[] normal,
                            float[] motion, float[] previous, FilmSpace space) {
        return temporal(w, h, color, albedo, normal, motion, previous, space, null);
    }

    // Return the filtered residual. Keep the same component out of both
    // frames so a bright star cannot leave a trail in the history.
    static float[] temporal(int w, int h, float[] color, float[] albedo, float[] normal,
                            float[] motion, float[] previous, FilmSpace space, StarGuide.Footprint stars) {
        ByteBuffer c = RenderQueue.floats(color), a = RenderQueue.floats(albedo), n = RenderQueue.floats(normal);
        ByteBuffer m = RenderQueue.floats(motion), p = previous != null ? RenderQueue.floats(previous) : null;
        ByteBuffer o = ByteBuffer.allocateDirect(color.length * 4).order(ByteOrder.nativeOrder());
        if (stars != null) stars.remove(c.asFloatBuffer());
        space.encode(c, 3);
        space.encode(a, 3);
        if (p != null) space.encode(p, 3);
        NativeBridge.denoiseTemporal(w, h, c, a, n, m, p, o, p == null);
        space.decode(o, 3);
        float[] out = new float[color.length];
        o.asFloatBuffer().get(out);
        return out;
    }

    /** World-space shading normals -> camera space (x right, y up, z toward the camera): the OptiX temporal models
     *  read the normal guide in camera space. camera = the offline camera block (forward 3..5, right 6..8, up 9..11). */
    static float[] cameraSpace(float[] n, float[] camera) {
        float[] o = new float[n.length];
        for (int i = 0; i + 2 < n.length; i += 3) {
            float x = n[i], y = n[i + 1], z = n[i + 2];
            o[i] = x * camera[6] + y * camera[7] + z * camera[8];
            o[i + 1] = x * camera[9] + y * camera[10] + z * camera[11];
            o[i + 2] = -(x * camera[3] + y * camera[4] + z * camera[5]);
        }
        return o;
    }

    /** Temporal denoising with 2x upscaling (OptiX TEMPORAL_UPSCALE2X): returns 2w x 2h RGB in the renderer row order. */
    static float[] upscale(int w, int h, float[] color, float[] albedo, float[] normal, float[] motion, boolean first) {
        return upscale(w, h, color, albedo, normal, motion, first, FilmSpace.OBSERVER);
    }

    static float[] upscale(int w, int h, float[] color, float[] albedo, float[] normal, float[] motion,
                           boolean first, FilmSpace space) {
        ByteBuffer c = RenderQueue.floats(color), a = RenderQueue.floats(albedo), n = RenderQueue.floats(normal);
        ByteBuffer m = motion != null ? RenderQueue.floats(motion) : null;
        ByteBuffer o = ByteBuffer.allocateDirect(color.length * 16).order(ByteOrder.nativeOrder());
        space.encode(c, 3);
        space.encode(a, 3);
        NativeBridge.denoiseUpscale(w, h, c, a, n, m, o, first);
        space.decode(o, 3);
        float[] out = new float[color.length * 4];
        o.asFloatBuffer().get(out);
        return out;
    }
}
