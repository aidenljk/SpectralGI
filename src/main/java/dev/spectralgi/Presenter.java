package dev.spectralgi;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL33C.*;

/** CUDA writes into a persistent OpenGL unpack buffer. Minecraft's full-resolution depth stays in place. */
final class Presenter {
    private static final String VERTEX = """
            #version 150
            out vec2 uv;
            void main() {
                vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                uv = p;
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
            """;
    private static final String FRAGMENT = """
            #version 150
            uniform sampler2D traced;
            in vec2 uv;
            out vec4 result;
            void main() {
                vec4 color = texture(traced, uv);
                if (color.a < 0.003) discard;
                result = color;
            }
            """;

    private int program, vao, texture, pbo, w, h;
    private ByteBuffer readback;
    private boolean interop = !Boolean.getBoolean("spectralgi.hostCopy");

    void initialize() {
        int vs = shader(GL_VERTEX_SHADER, VERTEX), fs = shader(GL_FRAGMENT_SHADER, FRAGMENT);
        program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        glDeleteShader(vs);
        glDeleteShader(fs);
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE)
            throw new IllegalStateException(glGetProgramInfoLog(program));
        vao = glGenVertexArrays();
    }

    private static int shader(int stage, String source) {
        int shader = glCreateShader(stage);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE)
            throw new IllegalStateException(glGetShaderInfoLog(shader));
        return shader;
    }

    double frame(int width, int height, float[] camera, int flags, int bounces, int photons) {
        // Raw GL calls are bracketed by exact restoration so Mojang's cached state stays valid.
        int oldUnit = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0);
        int oldTex = glGetInteger(GL_TEXTURE_BINDING_2D), oldPbo = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int oldProgram = glGetInteger(GL_CURRENT_PROGRAM), oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        boolean depth = glIsEnabled(GL_DEPTH_TEST), blend = glIsEnabled(GL_BLEND), cull = glIsEnabled(GL_CULL_FACE);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        boolean mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        int srcRGB=glGetInteger(GL_BLEND_SRC_RGB), dstRGB=glGetInteger(GL_BLEND_DST_RGB);
        int srcA=glGetInteger(GL_BLEND_SRC_ALPHA), dstA=glGetInteger(GL_BLEND_DST_ALPHA);
        int eqRGB=glGetInteger(GL_BLEND_EQUATION_RGB), eqA=glGetInteger(GL_BLEND_EQUATION_ALPHA);
        int row = glGetInteger(GL_UNPACK_ROW_LENGTH), rows = glGetInteger(GL_UNPACK_SKIP_ROWS);
        int pixels = glGetInteger(GL_UNPACK_SKIP_PIXELS), align = glGetInteger(GL_UNPACK_ALIGNMENT);
        try {
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0); glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0); glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            if (width != w || height != h) resize(width, height);
            double milliseconds;
            if (interop) {
                try {
                    milliseconds = NativeBridge.render(pbo, w, h, camera, flags, bounces, photons);
                } catch (RuntimeException failure) {
                    // A purely compute-capable NVIDIA device can still trace on a hybrid graphics machine.
                    String message = String.valueOf(failure.getMessage()).toLowerCase(java.util.Locale.ROOT);
                    if (!(message.contains("graphics") || message.contains("interop") || message.contains("registerbuffer")
                            || message.contains("mappedpointer") || message.contains("mapresources"))) throw failure;
                    SpectralClient.LOG.warn("CUDA/OpenGL interop unavailable, switching to host copies", failure);
                    NativeBridge.releasePbo(pbo);
                    interop = false;
                    milliseconds = hostFrame(camera, flags, bounces, photons);
                }
            } else milliseconds = hostFrame(camera, flags, bounces, photons);

            glBindTexture(GL_TEXTURE_2D, texture);
            if (interop) {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
            } else {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, readback);
            }
            glDisable(GL_DEPTH_TEST);
            glEnable(GL_BLEND);
            glBlendEquation(GL_FUNC_ADD);
            glBlendFuncSeparate(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA,GL_ZERO,GL_ONE);
            glDisable(GL_CULL_FACE);
            glDisable(GL_SCISSOR_TEST);
            glDepthMask(false);
            glUseProgram(program);
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            return milliseconds;
        } finally {
            glPixelStorei(GL_UNPACK_ROW_LENGTH, row); glPixelStorei(GL_UNPACK_SKIP_ROWS, rows);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, pixels); glPixelStorei(GL_UNPACK_ALIGNMENT, align);
            glUseProgram(oldProgram);
            glBindVertexArray(oldVao);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, oldPbo);
            glBindTexture(GL_TEXTURE_2D, oldTex);
            glActiveTexture(oldUnit);
            glDepthMask(mask);
            glBlendFuncSeparate(srcRGB,dstRGB,srcA,dstA);
            glBlendEquationSeparate(eqRGB,eqA);
            restore(GL_DEPTH_TEST, depth); restore(GL_BLEND, blend);
            restore(GL_CULL_FACE, cull); restore(GL_SCISSOR_TEST, scissor);
        }
    }

    private double hostFrame(float[] camera, int flags, int bounces, int photons) {
        if (readback == null) readback = MemoryUtil.memAlloc(Math.multiplyExact(w*h, 4));
        double milliseconds = NativeBridge.render(0, w, h, camera, flags, bounces, photons);
        NativeBridge.readback(readback);
        return milliseconds;
    }

    private void resize(int width, int height) {
        clearTarget();
        w = width; h = height;
        texture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, texture);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        if (interop) {
            pbo = glGenBuffers();
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
            glBufferData(GL_PIXEL_UNPACK_BUFFER, (long)w*h*4, GL_STREAM_DRAW);
        }
    }

    private static void restore(int cap, boolean enabled) { if (enabled) glEnable(cap); else glDisable(cap); }
    String mode() { return interop ? "cuda-gl" : "host-copy"; }
    private void clearTarget() {
        if (pbo != 0) {
            NativeBridge.releasePbo(pbo);
            glDeleteBuffers(pbo);
            pbo = 0;
        }
        if (texture != 0) { glDeleteTextures(texture); texture = 0; }
        if (readback != null) { MemoryUtil.memFree(readback); readback = null; }
    }
    void close() {
        clearTarget();
        if (vao != 0) glDeleteVertexArrays(vao);
        if (program != 0) glDeleteProgram(program);
    }
}
