package dev.spectralgi;

import org.lwjgl.opengl.ARBDrawBuffersBlend;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL33C.*;

/** Scope for raw GL passes. Leave Mojang's cached state and other renderers' bindings intact. */
final class GlState implements AutoCloseable {
    /**
     * A bound pixel buffer turns a client pointer into a buffer offset.
     * Vanilla also leaves row lengths and skips set after texture uploads.
     * A stale skip can take a transfer beyond the end of a direct buffer.
     */
    static final class Pixels implements AutoCloseable {
        private static final int[] STORES = {
            GL_UNPACK_ALIGNMENT, GL_UNPACK_ROW_LENGTH, GL_UNPACK_SKIP_PIXELS, GL_UNPACK_SKIP_ROWS,
            GL_UNPACK_IMAGE_HEIGHT, GL_UNPACK_SKIP_IMAGES, GL_UNPACK_SWAP_BYTES,
            GL_PACK_ALIGNMENT, GL_PACK_ROW_LENGTH, GL_PACK_SKIP_PIXELS, GL_PACK_SKIP_ROWS,
            GL_PACK_IMAGE_HEIGHT, GL_PACK_SKIP_IMAGES, GL_PACK_SWAP_BYTES
        };
        private final int[] values = new int[STORES.length];
        private final int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        private final int pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);

        Pixels() {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            for (int i = 0; i < STORES.length; i++) {
                int key = STORES[i];
                values[i] = glGetInteger(key);
                int clean = key == GL_UNPACK_ALIGNMENT || key == GL_PACK_ALIGNMENT ? 1 : 0;
                if (values[i] != clean) glPixelStorei(key, clean);
            }
        }

        @Override public void close() {
            for (int i = 0; i < STORES.length; i++) glPixelStorei(STORES[i], values[i]);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
        }
    }

    private final int[] textures, samplers, colors;
    private final int[] viewport = new int[4];
    private final int unit, program, vao, drawFbo, readFbo, depthFunc, readBuffer;
    private final boolean depth, cull, scissor, mask;
    private final Pixels pixels;
    private int[] blend;

    /** Capture only the contiguous texture units and draw targets this pass may change. */
    GlState(int units, int targets) {
        textures = new int[units];
        samplers = new int[units];
        colors = new int[targets];
        unit = glGetInteger(GL_ACTIVE_TEXTURE);
        program = glGetInteger(GL_CURRENT_PROGRAM);
        vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        drawFbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        readFbo = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        readBuffer = glGetInteger(GL_READ_BUFFER);
        glGetIntegerv(GL_VIEWPORT, viewport);
        depthFunc = glGetInteger(GL_DEPTH_FUNC);
        depth = glIsEnabled(GL_DEPTH_TEST);
        cull = glIsEnabled(GL_CULL_FACE);
        scissor = glIsEnabled(GL_SCISSOR_TEST);
        mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        for (int i = 0; i < units; ++i) {
            glActiveTexture(GL_TEXTURE0 + i);
            textures[i] = glGetInteger(GL_TEXTURE_BINDING_2D);
            samplers[i] = glGetInteger(GL_SAMPLER_BINDING);
            if (samplers[i] != 0) glBindSampler(i, 0);
        }
        glActiveTexture(GL_TEXTURE0);
        try (var stack = MemoryStack.stackPush()) {
            var b = stack.malloc(4);
            for (int i = 0; i < targets; i++) {
                glGetBooleani_v(GL_COLOR_WRITEMASK, i, b);
                int bits = glIsEnabledi(GL_BLEND, i) ? 16 : 0;
                for (int k = 0; k < 4; ++k) if (b.get(k) != 0) bits |= 1 << k;
                colors[i] = bits;
                glDisablei(GL_BLEND, i);
                glColorMaski(i, true, true, true, true);
            }
        }
        pixels = new Pixels();
    }

    /** The composite is the sole pass changing blend equations. Restrict it to colour target zero. */
    void premultiplied() {
        if (colors.length == 0 || blend != null) throw new IllegalStateException("Invalid composite scope");
        blend = new int[]{glGetInteger(GL_BLEND_SRC_RGB), glGetInteger(GL_BLEND_DST_RGB),
                glGetInteger(GL_BLEND_SRC_ALPHA), glGetInteger(GL_BLEND_DST_ALPHA),
                glGetInteger(GL_BLEND_EQUATION_RGB), glGetInteger(GL_BLEND_EQUATION_ALPHA)};
        glEnablei(GL_BLEND, 0);
        blendZero(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE, GL_FUNC_ADD, GL_FUNC_ADD);
    }

    private static void blendZero(int rgbSrc, int rgbDst, int aSrc, int aDst, int rgb, int alpha) {
        if (GL.getCapabilities().OpenGL40) {
            GL40C.glBlendFuncSeparatei(0, rgbSrc, rgbDst, aSrc, aDst);
            GL40C.glBlendEquationSeparatei(0, rgb, alpha);
        } else if (GL.getCapabilities().GL_ARB_draw_buffers_blend) {
            ARBDrawBuffersBlend.glBlendFuncSeparateiARB(0, rgbSrc, rgbDst, aSrc, aDst);
            ARBDrawBuffersBlend.glBlendEquationSeparateiARB(0, rgb, alpha);
        } else {
            glBlendFuncSeparate(rgbSrc, rgbDst, aSrc, aDst);
            glBlendEquationSeparate(rgb, alpha);
        }
    }

    @Override public void close() {
        pixels.close();
        glUseProgram(program);
        glBindVertexArray(vao);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawFbo);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, readFbo);
        glReadBuffer(readBuffer);
        glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        for (int i = textures.length - 1; i >= 0; --i) {
            glActiveTexture(GL_TEXTURE0 + i);
            glBindTexture(GL_TEXTURE_2D, textures[i]);
            glBindSampler(i, samplers[i]);
        }
        glActiveTexture(unit);
        glDepthFunc(depthFunc);
        glDepthMask(mask);
        if (blend != null) blendZero(blend[0], blend[1], blend[2], blend[3], blend[4], blend[5]);
        for (int i = 0; i < colors.length; ++i) {
            int bits = colors[i];
            glColorMaski(i, (bits & 1) != 0, (bits & 2) != 0, (bits & 4) != 0, (bits & 8) != 0);
            if ((bits & 16) != 0) glEnablei(GL_BLEND, i);
            else glDisablei(GL_BLEND, i);
        }
        set(GL_DEPTH_TEST, depth);
        set(GL_CULL_FACE, cull);
        set(GL_SCISSOR_TEST, scissor);
    }

    private static void set(int cap, boolean enabled) { if (enabled) glEnable(cap); else glDisable(cap); }
}
