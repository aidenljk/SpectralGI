package dev.spectralgi;

import static org.lwjgl.opengl.GL33C.*;

/** Snapshot of the raw GL state SpectralGI's passes touch, restored exactly so Mojang's cached state stays valid. */
final class GlState {
    private static final int UNITS = 6;
    private final int[] textures = new int[UNITS];
    private final int[] viewport = new int[4];
    private int unit, program, vao, unpack, pack, drawFbo, readFbo, depthFunc, readBuffer;
    private int srcRGB, dstRGB, srcA, dstA, eqRGB, eqA;
    private int row, rows, pixels, align, packRow, packRows, packPixels, packAlign;
    private boolean depth, blend, cull, scissor, mask;
    private final boolean[] colorMask = new boolean[4];

    GlState save() {
        unit = glGetInteger(GL_ACTIVE_TEXTURE);
        for (int i = 0; i < UNITS; ++i) { glActiveTexture(GL_TEXTURE0 + i); textures[i] = glGetInteger(GL_TEXTURE_BINDING_2D); }
        glActiveTexture(GL_TEXTURE0);
        program = glGetInteger(GL_CURRENT_PROGRAM); vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING); pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        drawFbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING); readFbo = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        readBuffer = glGetInteger(GL_READ_BUFFER);
        glGetIntegerv(GL_VIEWPORT, viewport);
        depthFunc = glGetInteger(GL_DEPTH_FUNC);
        depth = glIsEnabled(GL_DEPTH_TEST); blend = glIsEnabled(GL_BLEND); cull = glIsEnabled(GL_CULL_FACE);
        scissor = glIsEnabled(GL_SCISSOR_TEST); mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            var b = stack.malloc(4);
            glGetBooleanv(GL_COLOR_WRITEMASK, b);
            for (int i = 0; i < 4; ++i) colorMask[i] = b.get(i) != 0;
        }
        srcRGB = glGetInteger(GL_BLEND_SRC_RGB); dstRGB = glGetInteger(GL_BLEND_DST_RGB);
        srcA = glGetInteger(GL_BLEND_SRC_ALPHA); dstA = glGetInteger(GL_BLEND_DST_ALPHA);
        eqRGB = glGetInteger(GL_BLEND_EQUATION_RGB); eqA = glGetInteger(GL_BLEND_EQUATION_ALPHA);
        row = glGetInteger(GL_UNPACK_ROW_LENGTH); rows = glGetInteger(GL_UNPACK_SKIP_ROWS);
        pixels = glGetInteger(GL_UNPACK_SKIP_PIXELS); align = glGetInteger(GL_UNPACK_ALIGNMENT);
        packRow = glGetInteger(GL_PACK_ROW_LENGTH); packRows = glGetInteger(GL_PACK_SKIP_ROWS);
        packPixels = glGetInteger(GL_PACK_SKIP_PIXELS); packAlign = glGetInteger(GL_PACK_ALIGNMENT);
        // Client-memory transfers must not inherit vanilla's skip / row settings.
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0); glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
        glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0); glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0); glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0); glPixelStorei(GL_PACK_ALIGNMENT, 4);
        return this;
    }

    void restore() {
        glPixelStorei(GL_UNPACK_ROW_LENGTH, row); glPixelStorei(GL_UNPACK_SKIP_ROWS, rows);
        glPixelStorei(GL_UNPACK_SKIP_PIXELS, pixels); glPixelStorei(GL_UNPACK_ALIGNMENT, align);
        glPixelStorei(GL_PACK_ROW_LENGTH, packRow); glPixelStorei(GL_PACK_SKIP_ROWS, packRows);
        glPixelStorei(GL_PACK_SKIP_PIXELS, packPixels); glPixelStorei(GL_PACK_ALIGNMENT, packAlign);
        glUseProgram(program);
        glBindVertexArray(vao);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawFbo);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, readFbo);
        glReadBuffer(readBuffer);
        glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        for (int i = UNITS - 1; i >= 0; --i) { glActiveTexture(GL_TEXTURE0 + i); glBindTexture(GL_TEXTURE_2D, textures[i]); }
        glActiveTexture(unit);
        glDepthFunc(depthFunc);
        glDepthMask(mask);
        glColorMask(colorMask[0], colorMask[1], colorMask[2], colorMask[3]);
        glBlendFuncSeparate(srcRGB, dstRGB, srcA, dstA);
        glBlendEquationSeparate(eqRGB, eqA);
        set(GL_DEPTH_TEST, depth); set(GL_BLEND, blend); set(GL_CULL_FACE, cull); set(GL_SCISSOR_TEST, scissor);
    }

    private static void set(int cap, boolean enabled) { if (enabled) glEnable(cap); else glDisable(cap); }
}
