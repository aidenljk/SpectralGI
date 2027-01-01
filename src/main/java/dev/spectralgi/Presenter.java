package dev.spectralgi;

import java.nio.ByteBuffer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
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
            uniform float landscapeRange, deckBase, viewRanges[24];
            // Same sentinel as native/live/raster.h. Real hillside depths
            // can exceed 1000 blocks with the distant terrain layer.
            const float traceSkyThreshold = 9999.0;
            float projectedDepth(float z) {
                float zc = max(z * 0.998 - 0.02, 0.06);
                return clamp(0.5 * (depthTerms.x * -zc + depthTerms.y) / zc + 0.5, 0.0, 1.0);
            }
            float displayFog(vec3 p, float fog) {
                float d = max(length(p) - 8.0, 0.0) / 88.0;
                float air = aerial * d * d / (1.0 + d * d);
                return fog + (1.0 - fog) * air;
            }
            // Match atmosphere/extent.cuh. Keep blindness, dimension fog
            // and short custom fog ranges outside this distance transition.
            float groundEdge(vec3 p, float fog, float end) {
                if (landscapeRange <= 0.0 || end < 0.9 * landscapeRange) return fog;
                // A raster column can stand between a traced near section
                // and the horizon mesh. All three must use the same aperture.
                float radius = length(p.xz);
                if (radius <= landscapeRange) return 0.0;
                float s = mod(atan(p.z, p.x) * (24.0 / 6.28318530718), 24.0);
                int a = clamp(int(s), 0, 23), b = a == 23 ? 0 : a + 1;
                float reach = max(landscapeRange, mix(viewRanges[a], viewRanges[b], s - float(a)));
                float rise = p.y / max(length(p), 0.001);
                float ground = 1.0 - smoothstep(0.0, 0.025, rise);
                float high = max(p.y, 4200.0 * rise);
                float edge = smoothstep(0.0, max(64.0, .28 * reach), radius - reach);
                return edge * ground * smoothstep(0.0, 8.0, deckBase - high);
            }
            """ + LiveDisplay.GRADE;

    static void landscapeUniforms(int program, float[] lens) {
        float range = lens.length > 52 ? lens[52] : 0;
        float base = lens.length > 52 && ((int)lens[32] & 2) != 0 ?
                lens[41] - lens[1] - 28 * lens[25] : 1e6f;
        glUniform1f(glGetUniformLocation(program, "landscapeRange"), range);
        glUniform1f(glGetUniformLocation(program, "deckBase"), base);
        int location = glGetUniformLocation(program, "viewRanges[0]");
        if (location >= 0 && range > 0) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var ranges = stack.callocFloat(24);
                if (lens.length >= 128) ranges.put(lens, 104, 24).flip();
                glUniform1fv(location, ranges);
            }
        }
    }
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
            uniform int fogOn, fogShape, usePlate;
            uniform sampler2D plate;
            uniform vec4 fogColor;
            uniform vec2 fogRange;
            uniform mat4 invViewProj;
            in vec2 uv;
            out vec4 result;
            """ + ATMOSPHERE + DetailDepth.GLSL + """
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
                    if (z >= traceSkyThreshold) depth = 1.0;
                    else if (z > 0.0) {
                        depth = projectedDepth(z);
                        if (fogOn != 0) {
                            float ndc = (depthTerms.x * -z + depthTerms.y) / z;
                            vec4 c = invViewProj * vec4(uv * 2.0 - 1.0, ndc, 1.0);
                            vec3 pos = c.xyz / c.w;
                            float f = fogAmount(pos);
                            bool sky = usePlate != 0 && fogColor.a >= .999;
                            if (sky) f = groundEdge(pos, f, fogRange.y);
                            color.rgb = mix(color.rgb, fogColor.rgb * color.a, displayFog(pos, 0.0));
                            vec3 target = sky ? texture(plate, uv).rgb : fogColor.rgb;
                            color.rgb = mix(color.rgb, target * color.a, f);
                        }
                    }
                    if (useDepth == 0) depth = 0.0;
                }
                if (useDepth == 2) {
                    float front = texelFetch(rasterDepth,ivec2(gl_FragCoord.xy),0).r;
                    if (depth > front && (color.a < 0.999 || !promoted(front))) discard;
                }
                gl_FragDepth = depth;
                result = vec4(daylightLook(color.rgb, color.a), color.a);
            }
            """;

    private static final int PLATE_W = 384, PLATE_H = 216, PLATE_BYTES = 4 * PLATE_W * PLATE_H;
    private static final int VOLUME_BYTES = 8 * PLATE_W * PLATE_H;
    private static final int GLOW_W = PLATE_W / 2, GLOW_H = PLATE_H / 2;
    private static final int EXTRA_BYTES = PLATE_BYTES + VOLUME_BYTES + 8 * GLOW_W * GLOW_H;
    private int program, vao, texture, depthTexture, pbo, w, h, skyTexture;
    private final DetailDepth detailDepth = new DetailDepth();
    private int cloudTexture, glowTexture;
    private boolean skyActive, cloudActive, glowActive;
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
        glUniform1i(glGetUniformLocation(program, "plate"), 2);
        detailDepth.initialize(program);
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
    record Fog(LiveDisplay.Fog fade, org.joml.Matrix4f invViewProj, float[] lens) {}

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
        try (GlState state = new GlState(3, 0)) {
            glActiveTexture(GL_TEXTURE0);
            if (width != w || height != h) resize(width, height);
            double milliseconds;
            int medium = CameraMedium.current();
            if (interop) {
                try {
                    milliseconds = NativeBridge.renderAt(pbo, renderW, renderH, camera, flags, bounces, photons, medium);
                } catch (RuntimeException failure) {
                    // A purely compute-capable NVIDIA device can still trace on a hybrid graphics machine.
                    String message = String.valueOf(failure.getMessage()).toLowerCase(java.util.Locale.ROOT);
                    if (!(message.contains("graphics") || message.contains("interop") || message.contains("registerbuffer")
                            || message.contains("mappedpointer") || message.contains("mapresources"))) throw failure;
                    SpectralClient.LOG.warn("CUDA/OpenGL interop unavailable, switching to host copies", failure);
                    interop = false;
                    NativeBridge.dlss(0, 0, 0);
                    resize(renderW, renderH); // release the failed PBO and keep the internal ray budget
                    milliseconds = hostFrame(camera, flags, bounces, photons, medium);
                }
            } else milliseconds = hostFrame(camera, flags, bounces, photons, medium);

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
            skyActive = camera.length > 32 && ((int)camera[32] & 1) != 0;
            boolean capped = skyActive && camera.length > 52 && camera[23] > 0 && camera[23] < camera[52];
            cloudActive = capped && ((int)camera[32] & 2) != 0;
            // Without depth rejection even a transparent trace adds its
            // own premultiplied bloom in the final pass.
            glowActive = depthTested && capped && FarField.enabled && FarField.MATCH_BLOOM;
            if (skyActive) {
                glActiveTexture(GL_TEXTURE2);
                long start = (long)w*h*8;
                uploadPlate(skyTexture, PLATE_W, PLATE_H, GL_UNSIGNED_BYTE, start);
                if (cloudActive) uploadPlate(cloudTexture, PLATE_W, PLATE_H, GL_HALF_FLOAT, start + PLATE_BYTES);
                if (glowActive) uploadPlate(glowTexture, GLOW_W, GLOW_H, GL_HALF_FLOAT,
                        start + PLATE_BYTES + (cloudActive ? VOLUME_BYTES : 0));
                glActiveTexture(GL_TEXTURE0);
            }
            return milliseconds;
        }
    }

    int skyPlate() { return skyActive ? skyTexture : 0; }
    int cloudVolume() { return cloudActive ? cloudTexture : 0; }
    int glowPlate() { return glowActive ? glowTexture : 0; }

    private void uploadPlate(int target, int width, int height, int type, long offset) {
        glBindTexture(GL_TEXTURE_2D, target);
        if (interop) glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, type, offset);
        else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, type,
                    readback.position(Math.toIntExact(offset)));
            readback.clear();
        }
    }
    int tracedTexture() { return texture; }
    int tracedWidth() { return w; }
    int tracedHeight() { return h; }
    int tracedDepth() { return depthTested ? depthTexture : 0; }

    /** depthM22/M32: vanilla projection terms (view z -> clip z) for the depth-tested composite. */
    void composite(MinecraftClient client, Camera camera, Matrix4f projection, Matrix4f view, Fog fog, float daylight) {
        float depthM22=projection.m22(), depthM32=projection.m32();
        boolean cutouts=depthTested && detailDepth.prepare(client,camera);
        try (GlState state = new GlState(cutouts ? 5 : 3, 1)) {
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, texture);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, depthTexture);
            glActiveTexture(GL_TEXTURE0);
            boolean useDepth = depthTested;
            if (useDepth) {
                glEnable(GL_DEPTH_TEST);
                glDepthFunc(cutouts ? GL_ALWAYS : GL_LEQUAL);
            } else glDisable(GL_DEPTH_TEST);
            // Traced surfaces (water and glass included) write their depth, so vanilla particles drawn
            // later behind a traced water surface are hidden instead of painted over it.
            glDepthMask(useDepth);
            // The light look adds bloom over vanilla sky even where coverage is zero.
            state.premultiplied();
            glDisable(GL_CULL_FACE);
            glDisable(GL_SCISSOR_TEST);
            glUseProgram(program);
            glUniform2f(depthTermsUniform, depthM22, depthM32);
            glUniform1i(useDepthUniform, cutouts ? 2 : useDepth ? 1 : 0);
            glUniform1i(glGetUniformLocation(program, "usePlate"), skyActive ? 1 : 0);
            if (skyActive) {
                glActiveTexture(GL_TEXTURE2);
                glBindTexture(GL_TEXTURE_2D, skyTexture);
                glActiveTexture(GL_TEXTURE0);
            }
            glUniform1f(daylightUniform, daylight);
            boolean fogged = fog != null && fog.fade().end() > fog.fade().start();
            glUniform1i(fogOnUniform, fogged ? 1 : 0);
            if (fogged) {
                var fade = fog.fade();
                landscapeUniforms(program, fog.lens());
                glUniform1f(aerialUniform, fade.aerial());
                glUniform4f(fogColorUniform, fade.red(), fade.green(), fade.blue(), fade.alpha());
                glUniform2f(fogRangeUniform, fade.start(), fade.end());
                glUniform1i(fogShapeUniform, fade.sphere() ? 0 : 1);
            }
            if (fogged || cutouts) try (var stack = MemoryStack.stackPush()) {
                var inverse = fogged ? fog.invViewProj() : new Matrix4f(projection).mul(view).invert();
                glUniformMatrix4fv(invViewProjUniform, false, inverse.get(stack.mallocFloat(16)));
            }
            if (cutouts) detailDepth.bind();
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            if (cutouts) detailDepth.finish();
        }
    }

    private double hostFrame(float[] camera, int flags, int bounces, int photons, int medium) {
        if (readback == null) readback = MemoryUtil.memAlloc(Math.addExact(Math.multiplyExact(w*h, 8), EXTRA_BYTES));
        double milliseconds = NativeBridge.renderAt(0, w, h, camera, flags, bounces, photons, medium);
        NativeBridge.readbackFrame(readback);
        return milliseconds;
    }

    private static int plateTexture(int width, int height, int format, int type) {
        int id = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, id);
        glTexImage2D(GL_TEXTURE_2D, 0, format, width, height, 0, GL_RGBA, type, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        return id;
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
        skyTexture = plateTexture(PLATE_W, PLATE_H, GL_RGBA8, GL_UNSIGNED_BYTE);
        cloudTexture = plateTexture(PLATE_W, PLATE_H, GL_RGBA16F, GL_HALF_FLOAT);
        glowTexture = plateTexture(GLOW_W, GLOW_H, GL_RGBA16F, GL_HALF_FLOAT);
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
            glBufferData(GL_PIXEL_UNPACK_BUFFER, (long)w*h*8 + EXTRA_BYTES, GL_STREAM_DRAW);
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
        if (skyTexture != 0) { glDeleteTextures(skyTexture); skyTexture = 0; }
        if (cloudTexture != 0) { glDeleteTextures(cloudTexture); cloudTexture = 0; }
        if (glowTexture != 0) { glDeleteTextures(glowTexture); glowTexture = 0; }
        if (depthTexture != 0) { glDeleteTextures(depthTexture); depthTexture = 0; }
        if (readback != null) { MemoryUtil.memFree(readback); readback = null; }
    }
    void close() {
        detailDepth.close();
        clearTarget();
        if (vao != 0) glDeleteVertexArrays(vao);
        if (program != 0) glDeleteProgram(program);
    }
}
