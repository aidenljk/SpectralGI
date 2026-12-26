package dev.spectralgi;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL33C.*;

/** One independent exposure in a shader pack. Needs only a current GL context. */
final class PostFrame {
    static final float NEAR = .05f, FAR = 256f;

    @FunctionalInterface interface Filter {
        void draw(int source, int depth, int targetFbo, int w, int h, float centerDepth);
    }

    private PostFrame() {}

    // Caller holds GlState, including the pixel transfer bindings.
    static int[] process(float[] rgb, int w, int h, float[] depth, Filter filter) {
        if (w < 1 || h < 1 || (long) w * h > Integer.MAX_VALUE / 12 ||
                rgb.length < w * h * 3 || depth != null && depth.length < w * h)
            throw new IllegalArgumentException("Invalid post-process film dimensions");
        int source = glGenTextures(), target = glGenTextures(), targetFbo = glGenFramebuffers();
        int depthTexture = depth == null ? 0 : glGenTextures();
        try {
            float center = depth == null ? -1 : uploadDepth(depthTexture, depth, w, h);
            var data = MemoryUtil.memAllocFloat(w * h * 3);
            try {
                data.put(rgb, 0, w * h * 3).flip(); // linear film and GL use bottom-up rows
                glBindTexture(GL_TEXTURE_2D, source);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB32F, w, h, 0, GL_RGB, GL_FLOAT, data);
            } finally { MemoryUtil.memFree(data); }
            sample(GL_LINEAR);
            glBindTexture(GL_TEXTURE_2D, target);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
            sample(GL_NEAREST);
            glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("Incomplete shader pack output framebuffer");
            filter.draw(source, depthTexture, targetFbo, w, h, center);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, targetFbo);
            return read(w, h);
        } finally {
            glDeleteFramebuffers(targetFbo);
            glDeleteTextures(source);
            glDeleteTextures(target);
            if (depthTexture != 0) glDeleteTextures(depthTexture);
        }
    }

    // Positive camera-space distance to the hardware depth used by a
    // perspective projection. An empty or unbounded sample reads as sky.
    private static float uploadDepth(int id, float[] depth, int w, int h) {
        var data = MemoryUtil.memAllocFloat(w * h);
        try {
            for (int i = 0; i < w * h; ++i) {
                float z = depth[i];
                data.put(i, z > 0 ? Math.clamp(.5f + .5f * ((FAR + NEAR) / (FAR - NEAR)
                        - 2 * FAR * NEAR / ((FAR - NEAR) * Math.max(z, NEAR))), 0f, 1f) : 1f);
            }
            glBindTexture(GL_TEXTURE_2D, id);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, w, h, 0, GL_RED, GL_FLOAT, data);
            sample(GL_NEAREST);
            return data.get((h / 2) * w + w / 2);
        } finally { MemoryUtil.memFree(data); }
    }

    private static void sample(int mode) {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, mode);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mode);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }

    private static int[] read(int w, int h) {
        ByteBuffer pixels = MemoryUtil.memAlloc(w * h * 4);
        try {
            glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            int[] out = new int[w * h];
            for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                int k = 4 * ((h - 1 - y) * w + x);
                out[y * w + x] = (pixels.get(k) & 255) << 16 | (pixels.get(k + 1) & 255) << 8 | (pixels.get(k + 2) & 255);
            }
            return out;
        } finally { MemoryUtil.memFree(pixels); }
    }
}
