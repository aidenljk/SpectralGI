package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** OptiX temporal AOV denoising of cinema frames (flow from the previous camera, previous denoised frame). */
final class NativeDenoise {
    private NativeDenoise() {}

    static float[] temporal(int w, int h, float[] color, float[] albedo, float[] normal, float[] motion, float[] previous, boolean first) {
        ByteBuffer c = RenderQueue.floats(color), a = RenderQueue.floats(albedo), n = RenderQueue.floats(normal);
        ByteBuffer m = RenderQueue.floats(motion), p = previous != null ? RenderQueue.floats(previous) : null;
        ByteBuffer o = ByteBuffer.allocateDirect(color.length * 4).order(ByteOrder.nativeOrder());
        NativeBridge.denoiseTemporal(w, h, c, a, n, m, p, o, first || previous == null);
        float[] out = new float[color.length];
        o.asFloatBuffer().get(out);
        return out;
    }
}
