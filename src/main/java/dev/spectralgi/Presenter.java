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
    // Match the two sides of the trace boundary without baking the display look into the light fit.
    static final String ATMOSPHERE = """
            uniform float aerial, daylight;
            uniform vec2 depthTerms;
            float projectedDepth(float z) {
                float zc = max(z * 0.998 - 0.02, 0.06);
                return clamp(0.5 * (depthTerms.x * -zc + depthTerms.y) / zc + 0.5, 0.0, 1.0);
            }
            float displayFog(vec3 p, float fog) {
                float d = max(length(p) - 8.0, 0.0) / 88.0;
                float air = aerial * d * d / (1.0 + d * d);
                return fog + (1.0 - fog) * air;
            }
            // Open deep shade, but keep a steeper rise into warm sunlit midtones.
            // Both adjustments vanish at black and white. Neither feeds the meter or fit.
            vec3 daylightLook(vec3 c, float coverage) {
                vec3 x = min(c / max(coverage, 0.003), vec3(1.0));
                float y = dot(x, vec3(0.2126, 0.7152, 0.0722));
                vec3 toe = 0.09 * (1.0 - x) * (1.0 - x) / (x + 0.05);
                float sun = smoothstep(0.26, 0.62, y) * (1.0 - smoothstep(0.66, 0.84, y));
                return c + daylight * coverage * x * (1.0 - x) * (toe + sun * vec3(0.22, 0.16, 0.08));
            }
            """;
    // The traced image is depth-tested against vanilla's depth buffer: its first-hit
    // view depth goes through vanilla's projection, slightly towards the camera so identical surfaces
    // keep the traced colour, while nearer vanilla geometry the tracer has not received yet stays visible.
    private static final String FRAGMENT = """
            #version 150
            uniform sampler2D traced;
            uniform sampler2D tracedDepth;
            uniform int useDepth;
            // Vanilla's terrain fog (the world border of the render distance), applied to traced surfaces too: the trace
            // now reaches the render distance, and unfogged traced terrain ended in a hard line against the sky.
            uniform int fogOn, fogShape;
            uniform vec4 fogColor;
            uniform vec2 fogRange;
            uniform mat4 invViewProj;
            in vec2 uv;
            out vec4 result;
            """ + ATMOSPHERE + """
            float fogAmount(vec3 p) {
                float d = fogShape == 0 ? length(p) : max(length(p.xz), abs(p.y));
                if (d <= fogRange.x) return 0.0;
                return (d < fogRange.y ? smoothstep(fogRange.x, fogRange.y, d) : 1.0) * fogColor.a;
            }
            void main() {
                vec4 color = texture(traced, uv);    // premultiplied: rgb + dst (1 - a)
                if (color.a < 0.003 && max(color.r, max(color.g, color.b)) < 0.003) discard;
                float depth = 0.0;
                // Nothing traced here, only the light look's bloom: sky depth. It goes over vanilla's sky only, and it
                // must not write the 3x3-min depth of traced neighbours: vanilla water drawn after the composite
                // just outside the traced box failed against it (a 1-pixel row of bare floor under morning glitter).
                if (color.a < 0.003) depth = 1.0;
                else {
                    float z = texture(tracedDepth, uv).r;
                    if (z >= 1000.0) depth = 1.0;      // sky: only the light look's bloom goes over vanilla's sky
                    else if (z > 0.0) {
                        depth = projectedDepth(z);
                        if (fogOn != 0) {
                            float ndc = (depthTerms.x * -z + depthTerms.y) / z;
                            vec4 c = invViewProj * vec4(uv * 2.0 - 1.0, ndc, 1.0);
                            vec3 pos = c.xyz / c.w;
                            float f = displayFog(pos, fogAmount(pos));
                            color.rgb = mix(color.rgb, fogColor.rgb * color.a, f);
                        }
                    }
                    if (useDepth == 0) depth = 0.0;
                }
                gl_FragDepth = depth;
                result = vec4(daylightLook(color.rgb, color.a), color.a);
            }
            """;

    private int program, vao, texture, depthTexture, pbo, w, h;
    private int depthTermsUniform, useDepthUniform, fogOnUniform, fogShapeUniform, fogColorUniform, fogRangeUniform, invViewProjUniform;
    private int aerialUniform, daylightUniform;
    private ByteBuffer readback;
    private boolean interop = !Boolean.getBoolean("spectralgi.hostCopy");
    // -Dspectralgi.compositeDepth=false falls back to the plain alpha composite (no depth test).
    private final boolean depthTested = !"false".equals(System.getProperty("spectralgi.compositeDepth"));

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
        glUseProgram(program);
        glUniform1i(glGetUniformLocation(program, "traced"), 0);
        glUniform1i(glGetUniformLocation(program, "tracedDepth"), 1);
        glUseProgram(0);
        depthTermsUniform = glGetUniformLocation(program, "depthTerms");
        useDepthUniform = glGetUniformLocation(program, "useDepth");
        fogOnUniform = glGetUniformLocation(program, "fogOn");
        fogShapeUniform = glGetUniformLocation(program, "fogShape");
        fogColorUniform = glGetUniformLocation(program, "fogColor");
        fogRangeUniform = glGetUniformLocation(program, "fogRange");
        invViewProjUniform = glGetUniformLocation(program, "invViewProj");
        aerialUniform = glGetUniformLocation(program, "aerial");
        daylightUniform = glGetUniformLocation(program, "daylight");
    }

    /** Vanilla's terrain fog for the traced pixels (null = none, e.g. under water: the trace has the real medium). */
    record Fog(float[] color, float start, float end, boolean sphere, org.joml.Matrix4f invViewProj, float aerial) {}

    private static int shader(int stage, String source) {
        int shader = glCreateShader(stage);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE)
            throw new IllegalStateException(glGetShaderInfoLog(shader));
        return shader;
    }

    /** Traces the frame and uploads image + first-hit depth (textures tracedTexture / tracedDepth). */
    double prepare(int renderW, int renderH, int width, int height, float[] camera, int flags, int bounces, int photons) {
        // Raw GL calls are bracketed by exact restoration so Mojang's cached state stays valid.
        GlState state = new GlState().save();
        try {
            glActiveTexture(GL_TEXTURE0);
            if (width != w || height != h) resize(width, height);
            double milliseconds;
            if (interop) {
                try {
                    milliseconds = NativeBridge.render(pbo, renderW, renderH, camera, flags, bounces, photons);
                } catch (RuntimeException failure) {
                    // A purely compute-capable NVIDIA device can still trace on a hybrid graphics machine.
                    String message = String.valueOf(failure.getMessage()).toLowerCase(java.util.Locale.ROOT);
                    if (!(message.contains("graphics") || message.contains("interop") || message.contains("registerbuffer")
                            || message.contains("mappedpointer") || message.contains("mapresources"))) throw failure;
                    SpectralClient.LOG.warn("CUDA/OpenGL interop unavailable, switching to host copies", failure);
                    interop = false;
                    NativeBridge.dlss(0, 0, 0);
                    resize(renderW, renderH); // release the failed PBO and keep the internal ray budget
                    milliseconds = hostFrame(camera, flags, bounces, photons);
                }
            } else milliseconds = hostFrame(camera, flags, bounces, photons);

            glBindTexture(GL_TEXTURE_2D, texture);
            if (interop) {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
                // First-hit depth plane right after the colour image in the same buffer.
                glActiveTexture(GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_2D, depthTexture);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_FLOAT, (long)w*h*4);
                glActiveTexture(GL_TEXTURE0);
            } else {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, readback);
                glActiveTexture(GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_2D, depthTexture);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_FLOAT, readback.position(w*h*4));
                readback.clear();
                glActiveTexture(GL_TEXTURE0);
            }
            return milliseconds;
        } finally {
            state.restore();
        }
    }

    int tracedTexture() { return texture; }
    int tracedDepth() { return depthTested ? depthTexture : 0; }

    /** depthM22/M32: vanilla projection terms (view z -> clip z) for the depth-tested composite. */
    void composite(float depthM22, float depthM32, Fog fog, float daylight) {
        GlState state = new GlState().save();
        try {
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, texture);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, depthTexture);
            glActiveTexture(GL_TEXTURE0);
            boolean useDepth = depthTested;
            if (useDepth) {
                glEnable(GL_DEPTH_TEST);
                glDepthFunc(GL_LEQUAL);
            } else glDisable(GL_DEPTH_TEST);
            // Traced surfaces (water and glass included) write their depth, so vanilla particles drawn
            // later behind a traced water surface are hidden instead of painted over it.
            glDepthMask(useDepth);
            glEnable(GL_BLEND);
            glBlendEquation(GL_FUNC_ADD);
            // premultiplied colour (display pass): the light look's bloom is added over vanilla's sky where alpha is 0
            glBlendFuncSeparate(GL_ONE,GL_ONE_MINUS_SRC_ALPHA,GL_ZERO,GL_ONE);
            glDisable(GL_CULL_FACE);
            glDisable(GL_SCISSOR_TEST);
            glUseProgram(program);
            glUniform2f(depthTermsUniform, depthM22, depthM32);
            glUniform1i(useDepthUniform, useDepth ? 1 : 0);
            glUniform1f(daylightUniform, daylight);
            boolean fogged = fog != null && fog.end() > fog.start();
            glUniform1i(fogOnUniform, fogged ? 1 : 0);
            if (fogged) {
                glUniform1f(aerialUniform, fog.aerial());
                float[] c = fog.color();
                glUniform4f(fogColorUniform, c[0], c[1], c[2], c.length > 3 ? c[3] : 1);
                glUniform2f(fogRangeUniform, fog.start(), fog.end());
                glUniform1i(fogShapeUniform, fog.sphere() ? 0 : 1);
                try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
                    glUniformMatrix4fv(invViewProjUniform, false, fog.invViewProj().get(stack.mallocFloat(16)));
                }
            }
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
        } finally {
            state.restore();
        }
    }

    private double hostFrame(float[] camera, int flags, int bounces, int photons) {
        if (readback == null) readback = MemoryUtil.memAlloc(Math.multiplyExact(w*h, 8));
        double milliseconds = NativeBridge.render(0, w, h, camera, flags, bounces, photons);
        NativeBridge.readbackFrame(readback);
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
        depthTexture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, depthTexture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, w, h, 0, GL_RED, GL_FLOAT, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        if (interop) {
            // RGBA8 image followed by the float first-hit depth plane.
            pbo = glGenBuffers();
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
            glBufferData(GL_PIXEL_UNPACK_BUFFER, (long)w*h*8, GL_STREAM_DRAW);
        }
    }

    private static void restore(int cap, boolean enabled) { if (enabled) glEnable(cap); else glDisable(cap); }
    String mode() { return interop ? "cuda-gl" : "host-copy"; }
    boolean interop() { return interop; }
    private void clearTarget() {
        if (pbo != 0) {
            NativeBridge.releasePbo(pbo);
            glDeleteBuffers(pbo);
            pbo = 0;
        }
        if (texture != 0) { glDeleteTextures(texture); texture = 0; }
        if (depthTexture != 0) { glDeleteTextures(depthTexture); depthTexture = 0; }
        if (readback != null) { MemoryUtil.memFree(readback); readback = null; }
    }
    void close() {
        clearTarget();
        if (vao != 0) glDeleteVertexArrays(vao);
        if (program != 0) glDeleteProgram(program);
    }
}
