package dev.spectralgi;

import dev.spectralgi.PostChain.Input;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.MinecraftClient;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Runs the post-processing tail of a shader pack (ShaderPack) on the finished frame: real time at the end of
 * GameRenderer.renderWorld (world, entities, hand; before the HUD), and on offline renders (processImage).
 *
 * Which passes run: every composite / final program is compiled and linked; the samplers a linked program really uses
 * (active uniforms, after the pack's own #if logic) decide what it needs. The tail [s, end) runs for the smallest s such
 * that every pass in it reads only colortex0 (the frame), buffers written by earlier passes of the tail (or kept across
 * frames by the tail itself: TAA history), depth, noise or the pack's custom textures. A pass that needs the pack's
 * G-buffers (normals, material ids, specular data), shadow maps or voxel data is lighting / GI / reflections - SpectralGI
 * already did that - so it and everything before it are left out.
 * Input: colortex0 = the frame in linear light. If the tail tonemaps (tonemap / ACES / Uncharted / Reinhard / filmic /
 * Lottes / Hable / AgX in its code), colortex0 is scene-referred: SpectralGI's tonemap (ACES fit) is inverted.
 * Buffers: OptiFine's ping-pong semantics (a pass reads the current texture of a buffer and writes its alternate;
 * written buffers flip), formats / clear / mipmap settings from the pack's declarations.
 */
public final class ShaderPost {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("SpectralGI");
    static volatile boolean enabled = Settings.flag("shaderPackOn", false);
    static volatile String packName = Settings.text("shaderPack", "");
    /** Full tail (default): a composite pass may read buffers no running pass wrote - the pack's own G-buffer data. It sees
     *  them cleared, as the pack itself does where nothing was drawn, so the bloom, tonemap, grading and anti-aliasing
     *  passes that only consult a material mask run with the pack's look. false: such a pass and everything before it
     *  are left out (the rule before v0.1; config shaderPackFull). Passes that need shadow maps, or the output of a
     *  pass that is left out, never run. */
    static volatile boolean fullTail = Settings.flag("shaderPackFull", true);
    /** Strength of the pack's look: 1 = as the pack draws it; above 1 its difference to SpectralGI's own picture is
     *  exaggerated, below 1 blended back (0 = SpectralGI's picture). Config shaderPackStrength, F7 More. */
    static volatile float strength = Settings.number("shaderPackStrength", 1f, 0f, 3f);
    // An offline exposure must never resize the real-time buffers or
    // replace the previous frame, camera matrices or temporal history.
    private static ShaderPost active, offlineActive;
    private static Path offlineLoaded;
    private static String loadedName = "", failure = "";
    private static int loadedDimension = Integer.MIN_VALUE;
    private static boolean failed;

    /** One line for the settings screen. */
    static String status() { return failed ? Lang.get("spectralgi.pack.status.failed", failure) : active == null ? "" : active.describe(true); }

    /** Forget the loaded pack (selection changed, resources reloaded). */
    static void reload() {
        if (active != null) active.destroy();
        if (offlineActive != null) offlineActive.destroy();
        active = null; offlineActive = null; loadedName = ""; offlineLoaded = null; failed = false; failure = "";
    }

    private static final class Program {
        final ShaderPack.Pass pass; final int id; final Map<String, int[]> uniforms = new HashMap<>();   // name -> {location, type}
        final Set<String> samplers = new HashSet<>();
        String failure = "";
        Program(ShaderPack.Pass pass, int id) { this.pass = pass; this.id = id; }
    }

    private final ShaderPack pack;
    private final boolean allowClearedBuffers;
    private float offlineStrength;
    private final List<Program> programs = new ArrayList<>();
    private List<Program> tail, offlineTail;
    private PostChain.Plan live, noDepth;
    private final boolean[] used = new boolean[16];           // buffers the tails read or write (only those get textures)
    private final int[][] textures = new int[16][2];
    private final int[] current = new int[16];
    private final Map<String, Integer> custom = new HashMap<>();
    private int noise, fbo, vao, capture, copy, blend, finalTexture, blendTexture, width, height;
    private final int[] captureUniforms = new int[3], copyUniforms = new int[2], blendUniforms = new int[3];
    /** The camera block of the offline render being processed (null: real time, or a render without one). */
    private float[] offlineCamera;
    private float offlineCenter = -1;                       // its depth at the image centre (depth of field focus), < 0: none
    private int textureUnits = 2, drawTargets = 1;
    private int depthPbo; private boolean depthPending; private float centerDepth = .5f;
    private final PostUniforms uniforms = new PostUniforms();
    private int frameCounter;

    private ShaderPost(ShaderPack pack, boolean full) {
        this.pack = pack;
        this.allowClearedBuffers = full;
        try (var state = new GlState(1, 0)) {
            initialize();
        } catch (RuntimeException | Error failure) {
            destroy();
            throw failure;
        }
    }

    private void initialize() {
        for (ShaderPack.Pass p : pack.passes) {
            int id = link(p.name, p.vertex, p.fragment);
            Program prog = new Program(p, id);
            programs.add(prog);
            if (id == 0) prog.failure = "did not link";
            else inspect(prog);
        }
        choose();
        vao = glGenVertexArrays();
        fbo = glGenFramebuffers();
        capture = link("capture", BLIT_VERTEX, CAPTURE);
        copy = link("copy", BLIT_VERTEX, COPY);
        if (capture == 0 || copy == 0) throw new IllegalStateException("Could not link shader pack blit");
        captureUniforms[0] = glGetUniformLocation(capture, "frame");
        captureUniforms[1] = glGetUniformLocation(capture, "hdr");
        copyUniforms[0] = glGetUniformLocation(copy, "image");
        copyUniforms[1] = glGetUniformLocation(copy, "encode");
        blend = link("blend", BLIT_VERTEX, BLEND);
        if (blend != 0) {
            blendUniforms[0] = glGetUniformLocation(blend, "base");
            blendUniforms[1] = glGetUniformLocation(blend, "styled");
            blendUniforms[2] = glGetUniformLocation(blend, "strength");
        }
        depthPbo = glGenBuffers();
        glBindBuffer(GL_PIXEL_PACK_BUFFER, depthPbo);
        glBufferData(GL_PIXEL_PACK_BUFFER, 4, GL_STREAM_READ);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        noise = makeNoise(pack.customTextures.get("noisetex"), pack.noiseResolution);
        for (var e : pack.customTextures.entrySet()) if (!e.getKey().equals("noisetex")) { int t = image(e.getValue()); if (t != 0) custom.put(e.getKey(), t); }
    }

    // ---- choosing the tail
    // Only floating or normalized 2D textures are bound by this renderer.
    // Include cube arrays, integer and multisample samplers in the check.
    private static boolean samplerType(int type) {
        return type >= GL_SAMPLER_1D && type <= GL_SAMPLER_2D_RECT_SHADOW
                || type >= GL_SAMPLER_1D_ARRAY && type <= GL_SAMPLER_CUBE_SHADOW
                || type >= GL_INT_SAMPLER_1D && type <= GL_UNSIGNED_INT_SAMPLER_BUFFER
                || type >= 0x900C && type <= 0x900F || type >= 0x9108 && type <= 0x910D;
    }

    private void inspect(Program p) {
        if (p.pass.drawBuffers.length > Math.min(8, glGetInteger(GL_MAX_DRAW_BUFFERS))) {
            p.failure = "unsupported render targets";
        }
        if (glGetProgrami(p.id, GL_ACTIVE_UNIFORM_BLOCKS) > 0) p.failure = "uniform block";
        int count = glGetProgrami(p.id, GL_ACTIVE_UNIFORMS);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer size = stack.mallocInt(1), type = stack.mallocInt(1);
            for (int i = 0; i < count; ++i) {
                String name = glGetActiveUniform(p.id, i, size, type);
                if (name.endsWith("[0]")) name = name.substring(0, name.length() - 3);
                int t = type.get(0);
                p.uniforms.put(name, new int[]{glGetUniformLocation(p.id, name), t});
                if (t >= 0x904C && t <= 0x906C) p.failure = "image " + name;
                if (!samplerType(t)) continue;
                if (t != GL_SAMPLER_2D || size.get(0) != 1) {
                    p.failure = "unsupported sampler type or array " + name;
                    continue;
                }
                p.samplers.add(name);
                if (ShaderPack.colortex(name) < 0 && !PostChain.DEPTH.contains(name)
                        && !name.equals("noisetex") && !pack.customTextures.containsKey(name)) {
                    p.failure = name.startsWith("shadow") ? "shadow maps (" + name + ")" : "sampler " + name;
                }
            }
        }
    }

    private void choose() {
        var stages = programs.stream().map(p -> PostChain.stage(p.pass, p.samplers, p.failure)).toList();
        live = PostChain.choose(stages, pack.persistent, allowClearedBuffers, true);
        noDepth = PostChain.choose(stages, pack.persistent, allowClearedBuffers, false);
        tail = programs.subList(live.first(), programs.size());
        offlineTail = programs.subList(noDepth.first(), programs.size());
        used[live.source()] = used[noDepth.source()] = true;
        // A tail without depth is always a suffix of the live selection.
        for (Program p : tail) requireTargets(p);
        LOG.info("Shader pack {}: {}{}", pack.name, describe(false),
                live.reason().isEmpty() ? "" : "; first pass left out: " + live.reason());
        for (String note : pack.notes) LOG.info("Shader pack {}: {}", pack.name, note);
        for (Program p : programs) LOG.info("Shader pack {}: {} writes {} reads {}{}", pack.name, p.pass.name,
                java.util.Arrays.toString(p.pass.drawBuffers), p.samplers, p.failure.isEmpty() ? "" : " (" + p.failure + ")");
        LOG.info("Shader pack {}: offline renders run the same passes with their depth AOV; without it {}", pack.name,
                offlineTail.isEmpty() ? "nothing" : offlineTail.get(0).pass.name + ".." + offlineTail.get(offlineTail.size() - 1).pass.name);
    }

    private void requireTargets(Program p) {
        drawTargets = Math.max(drawTargets, p.pass.drawBuffers.length);
        textureUnits = Math.max(textureUnits, p.samplers.size());
        if (!p.pass.isFinal) for (int b : p.pass.drawBuffers) used[b] = true;
        for (String s : p.samplers) {
            int b = ShaderPack.colortex(s);
            if (b >= 0) used[b] = true;
        }
    }

    /** One line for the settings screen (localized) or the log (English): which passes run on what input. */
    private String describe(boolean localized) {
        java.util.function.BiFunction<String, Object[], String> t = (key, args) -> localized ? Lang.get(key, args) : Lang.english(key, args);
        Object[] none = {};
        String head = pack.kind == ShaderPack.Kind.PATH_TRACED ? t.apply("spectralgi.pack.status.ptgi", none) : "";
        String reason = live.reason();
        Input input = live.input();
        if (tail.isEmpty()) return head + t.apply("spectralgi.pack.status.none", none) + (reason.isEmpty() ? "" : " (" + reason + ")");
        String range = tail.get(0).pass.name + (tail.size() > 1 ? ".." + tail.get(tail.size() - 1).pass.name : "");
        String in = t.apply(input == Input.SCENE ? "spectralgi.pack.input.scene" : input == Input.LINEAR ? "spectralgi.pack.input.linear" : "spectralgi.pack.input.display", none);
        return head + t.apply("spectralgi.pack.status.runs", new Object[]{range, tail.size(), programs.size(), "colortex" + live.source(), in});
    }

    // ---- real time
    /** End of GameRenderer.renderWorld (render thread). */
    public static void frame() {
        if (!enabled || packName.isEmpty() || failed) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null) return;
        int dimension = client.world.getRegistryKey() == net.minecraft.world.World.NETHER ? -1
                : client.world.getRegistryKey() == net.minecraft.world.World.END ? 1 : 0;
        try {
            if (active == null || !loadedName.equals(packName) || loadedDimension != dimension) {
                reload();
                ShaderPack pack = ShaderPack.load(packName, dimension);
                active = new ShaderPost(pack, fullTail);
                loadedName = packName; loadedDimension = dimension;
            }
            if (active.tail.isEmpty()) return;
            var fb = client.getFramebuffer();
            active.run(fb.fbo, fb.getColorAttachment(), fb.getDepthAttachment(), fb.textureWidth, fb.textureHeight, active.tail);
        } catch (Exception | LinkageError e) {
            failed = true;
            failure = String.valueOf(e.getMessage());
            LOG.error("Shader pack {} failed", packName, e);
            if (client.player != null) client.player.sendMessage(Lang.text("spectralgi.pack.message", status()), false);
        }
    }

    private static ShaderPost offline(ShaderPack pack, boolean full) {
        if (offlineActive == null || offlineActive.pack != pack || offlineActive.allowClearedBuffers != full) {
            if (offlineActive != null) offlineActive.destroy();
            offlineActive = null;
            offlineLoaded = null;
            offlineActive = new ShaderPost(pack, full);
        }
        return offlineActive;
    }

    /** Include actual linked passes and inputs in the take identity. Some drivers
     * reject programs that compile on others. No enabled passes means plain PNGs. */
    static String offlinePasses(ShaderPack pack, boolean full) {
        ShaderPost p = offline(pack, full);
        if (p.tail.isEmpty()) return "";
        return signature(p.live, p.tail) + " " + signature(p.noDepth, p.offlineTail) + " " + (p.blend != 0);
    }

    private static String signature(PostChain.Plan plan, List<Program> passes) {
        return plan.source() + ">" + plan.output() + " " + plan.input() + " "
                + passes.stream().map(v -> v.pass.name).toList();
    }

    static int[] expose(ShaderPack pack, boolean full, float amount, String selection,
                        float[] rgb, int w, int h, float[] depth, float[] camera) {
        if (!selection.equals(offlinePasses(pack, full)))
            throw new IllegalStateException("Available shader passes changed during the render");
        return offlineActive.process(rgb, w, h, depth, camera, amount);
    }

    /** Offline: the pack's tail (without depth readers) on a linear HDR image (exposure applied: 1 = white), written to an
     *  sRGB RGBA8 image with the pack `name`. Render thread only. Returns null if it has nothing to run. */
    static int[] processImage(float[] rgb, int w, int h, String name) throws Exception { return processImage(rgb, w, h, name, null, null); }

    /** As above with the render's view: depth = view depth of the first surface per pixel (blocks along the camera axis,
     *  renderer row order, 0 = sky) becomes the pack's depth buffer, so the passes that read depth (depth of field, fog,
     *  temporal anti-aliasing and whatever shares a program with them: often the tonemap) run as in the game; camera =
     *  the frame's camera block (CameraFrame layout) gives the pack its matrices, sun, time and weather. Either may be
     *  null: without depth only the passes that need none run, without a camera the uniforms keep the game's state. */
    static int[] processImage(float[] rgb, int w, int h, String name, float[] depth, float[] camera) throws Exception {
        if (name.isEmpty()) return null;
        return processImage(ShaderPack.directory(), rgb, w, h, name, depth, camera);
    }

    /** Same render path for a supplied pack directory and a current GL context. */
    static int[] processImage(Path directory, float[] rgb, int w, int h, String name,
                              float[] depth, float[] camera) throws Exception {
        if (name.isEmpty()) return null;
        Path location = directory.toAbsolutePath().normalize().resolve(name).normalize();
        if (offlineActive == null || !location.equals(offlineLoaded) || offlineActive.allowClearedBuffers != fullTail) {
            offline(ShaderPack.load(directory, name, 0), fullTail);
            offlineLoaded = location;
        }
        return offlineActive.process(rgb, w, h, depth, camera, strength);
    }

    private int[] process(float[] rgb, int w, int h, float[] depth, float[] camera, float amount) {
        final boolean withDepth = depth != null && depth.length >= (long) w * h && !tail.isEmpty();
        if (!withDepth && offlineTail.isEmpty()) return null;
        if (camera != null && camera.length < 32) throw new IllegalArgumentException("Incomplete post-process camera");
        offlineCamera = camera;
        offlineStrength = amount;
        try (var state = new GlState(textureUnits, drawTargets)) {
            return PostFrame.process(rgb, w, h, withDepth ? depth : null, this::runOffline);
        } finally {
            offlineCamera = null;
            offlineCenter = -1;
        }
    }

    /** A supplied depth AOV can also drive the passes that sample the live depth buffer. */
    private void runOffline(int source, int depthTexture, int targetFbo, int w, int h, float center) {
        offlineCenter = center;
        final List<Program> list = depthTexture != 0 ? tail : offlineTail;
        var plan = depthTexture != 0 ? live : noDepth;
        int buffer = plan.source();
        Input mode = plan.input();
        glDisable(GL_DEPTH_TEST); glDisable(GL_CULL_FACE); glDisable(GL_SCISSOR_TEST);
        ensure(w, h);
        glDepthMask(false);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        attach(new int[]{buffer});
        glViewport(0, 0, w, h);
        glUseProgram(capture);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, source);
        glUniform1i(captureUniforms[0], 0);
        glUniform1i(captureUniforms[1], mode == Input.SCENE ? 2 : mode == Input.LINEAR ? 3 : 5);   // input: linear HDR
        glBindVertexArray(vao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        flip(buffer);
        clearBuffers(true, buffer);
        final boolean blended = Math.abs(offlineStrength - 1f) > .005f && blend != 0;
        passes(list, depthTexture, blended ? 0 : targetFbo, w, h, plan);
        if (blended) {
            // SpectralGI's own picture of the source (its tonemap, display-encoded) as the base of the strength blend
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            target(blendTexture);
            glViewport(0, 0, w, h);
            glUseProgram(capture);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, source);
            glUniform1i(captureUniforms[0], 0);
            glUniform1i(captureUniforms[1], 5);
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
            drawBlend(blendTexture, finalTexture, w, h, offlineStrength);
        }
    }

    /** base + strength x (styled - base) into the bound framebuffer (display-encoded values, clamped). */
    private void drawBlend(int base, int styled, int w, int h, float amount) {
        glViewport(0, 0, w, h);
        glUseProgram(blend);
        glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, styled);
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, base);
        glUniform1i(blendUniforms[0], 0); glUniform1i(blendUniforms[1], 1); glUniform1f(blendUniforms[2], amount);
        glBindVertexArray(vao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    private void run(int mainFbo, int mainColor, int mainDepth, int w, int h, List<Program> list) {
        try (var state = new GlState(textureUnits, drawTargets)) {
            glDisable(GL_DEPTH_TEST); glDisable(GL_CULL_FACE); glDisable(GL_SCISSOR_TEST);
            ensure(w, h);
            glDepthMask(false);
            readCenterDepth(mainFbo, w, h);
            int frameBuffer = live.source();
            Input input = live.input();
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            attach(new int[]{frameBuffer});
            glViewport(0, 0, w, h);
            glUseProgram(capture);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, mainColor);
            glUniform1i(captureUniforms[0], 0);
            glUniform1i(captureUniforms[1], input == Input.SCENE ? 1 : input == Input.LINEAR ? 0 : 4);
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            flip(frameBuffer);
            clearBuffers(false, frameBuffer);
            passes(list, mainDepth, 0, w, h, live);
            // the pack's look at the chosen strength: blended with (or extrapolated from) the frame as SpectralGI drew it
            int result = finalTexture;
            if (Math.abs(strength - 1f) > .005f && blend != 0) {
                glBindFramebuffer(GL_FRAMEBUFFER, fbo);
                target(blendTexture);
                drawBlend(mainColor, finalTexture, w, h, strength);
                result = blendTexture;
            }
            // the result back into Minecraft's framebuffer (colour only)
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            target(result);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);
            glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        }
        ++frameCounter;
    }

    /** The tail; the last image goes to finalTexture (target 0) or to targetFbo (offline). */
    private void passes(List<Program> list, int depth, int targetFbo, int w, int h, PostChain.Plan plan) {
        uniforms.prepare(w, h, offlineCamera, offlineCenter >= 0 ? offlineCenter : centerDepth, frameCounter);
        boolean finalRan = false;
        for (Program p : list) {
            boolean isFinal = p.pass.isFinal;
            if (isFinal) {
                if (targetFbo != 0) glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
                else { glBindFramebuffer(GL_FRAMEBUFFER, fbo); target(finalTexture); }
                glViewport(0, 0, w, h);
            } else {
                glBindFramebuffer(GL_FRAMEBUFFER, fbo);
                attach(p.pass.drawBuffers);
                int vw = Math.max(1, Math.round(w * p.pass.scale)), vh = Math.max(1, Math.round(h * p.pass.scale));
                glViewport(Math.round(w * p.pass.offsetX), Math.round(h * p.pass.offsetY), vw, vh);
            }
            glUseProgram(p.id);
            bind(p, depth);
            uniforms.apply(p.uniforms);
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            if (isFinal) { finalRan = true; continue; }
            for (int b : p.pass.drawBuffers) flip(b);
        }
        if (!finalRan) {
            // A chain can take the frame from colortex3 and finish on colortex0.
            int frame = plan.output();
            Input mode = plan.input();
            if (targetFbo != 0) glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
            else { glBindFramebuffer(GL_FRAMEBUFFER, fbo); target(finalTexture); }
            glViewport(0, 0, w, h);
            glUseProgram(copy);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, textures[frame][current[frame]]);
            glUniform1i(copyUniforms[0], 0);
            glUniform1i(copyUniforms[1], mode == Input.SCENE ? 2 : mode == Input.LINEAR ? 1 : 0);
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
        }
    }

    private void flip(int b) {
        current[b] ^= 1;
        refreshLevels(b, textures[b][current[b]]);
    }

    private void refreshLevels(int b, int texture) {
        if (!pack.mipmapped[b]) return;
        glBindTexture(GL_TEXTURE_2D, texture);
        glGenerateMipmap(GL_TEXTURE_2D);
    }

    private void bind(Program p, int depth) {
        int unit = 0;
        for (String s : p.samplers) {
            int[] loc = p.uniforms.get(s);
            int b = ShaderPack.colortex(s), tex;
            if (b >= 0) tex = textures[b][current[b]];
            else if (PostChain.DEPTH.contains(s)) tex = depth;
            else if (s.equals("noisetex")) tex = noise;
            else tex = custom.getOrDefault(s, 0);
            glActiveTexture(GL_TEXTURE0 + unit);
            glBindTexture(GL_TEXTURE_2D, tex);
            if (loc != null) glUniform1i(loc[0], unit);
            ++unit;
        }
        glActiveTexture(GL_TEXTURE0);
    }

    /** Depth at the screen centre, read back one frame late (no stall), smoothed: DOF focus. */
    private void readCenterDepth(int mainFbo, int w, int h) {
        try {
            glBindBuffer(GL_PIXEL_PACK_BUFFER, depthPbo);
            if (depthPending) {
                ByteBuffer b = glMapBuffer(GL_PIXEL_PACK_BUFFER, GL_READ_ONLY);
                if (b != null) {
                    float d = b.getFloat(0);
                    glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
                    if (d > 0 && d <= 1) centerDepth += (d - centerDepth) * .1f;
                }
            }
            glBindFramebuffer(GL_READ_FRAMEBUFFER, mainFbo);
            glReadPixels(w / 2, h / 2, 1, 1, GL_DEPTH_COMPONENT, GL_FLOAT, 0L);
            depthPending = true;
        } finally { glBindBuffer(GL_PIXEL_PACK_BUFFER, 0); }
    }

    // ---- buffers
    private void ensure(int w, int h) {
        if (w == width && h == height && finalTexture != 0) return;
        destroyBuffers();
        width = w; height = h;
        allocate(w, h);
        // new buffers start cleared, persistent ones included
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        for (int b = 0; b < 16; ++b) for (int k = 0; k < 2; ++k) if (used[b]) clear(b, textures[b][k]);
    }
    private void allocate(int w, int h) {
        for (int b = 0; b < 16; ++b) for (int k = 0; k < 2; ++k) {
            if (!used[b]) continue;
            int t = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, t);
            int[] f = format(pack.formats[b], b == 0 || b == live.source() || b == noDepth.source());
            glTexImage2D(GL_TEXTURE_2D, 0, f[0], w, h, 0, f[1], f[2], (ByteBuffer) null);
            if (pack.mipmapped[b]) { glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR); }
            else filter(GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            textures[b][k] = t;
        }
        finalTexture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, finalTexture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        filter(GL_NEAREST);
        blendTexture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, blendTexture);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        filter(GL_NEAREST);
        java.util.Arrays.fill(current, 0);
    }

    private void clearBuffers(boolean all, int frame) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        for (int b = 0; b < 16; ++b) {
            if (b == frame || !used[b] || (pack.persistent[b] && !all)) continue;
            clear(b, textures[b][current[b]]);
        }
    }

    private static final float[] WHITE = {1, 1, 1, 1}, BLACK = {0, 0, 0, 0};

    private void clear(int b, int texture) {
        target(texture);
        float[] color = pack.clearColors[b];
        glViewport(0, 0, width, height);
        glClearBufferfv(GL_COLOR, 0, color != null ? color : b == 1 ? WHITE : BLACK);
        refreshLevels(b, texture);
    }

    /** A pass writes the alternate texture of each of its buffers (ping-pong; the caller flips them afterwards). */
    private void attach(int[] buffers) {
        int[] draw = new int[buffers.length];
        for (int i = 0; i < buffers.length; ++i) {
            int b = buffers[i];
            attachTexture(i, textures[b][current[b] ^ 1]);
            draw[i] = GL_COLOR_ATTACHMENT0 + i;
        }
        for (int i = buffers.length; i < 8; ++i) glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + i, GL_TEXTURE_2D, 0, 0);
        glDrawBuffers(draw);
    }

    /** Our framebuffer with one colour target (nothing else attached: no feedback with sampled textures). */
    private static void target(int texture) {
        attachTexture(0, texture);
        for (int i = 1; i < 8; ++i) attachTexture(i, 0);
        glDrawBuffers(GL_COLOR_ATTACHMENT0);
    }

    private static void attachTexture(int index, int texture) {
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + index, GL_TEXTURE_2D, texture, 0);
    }

    /** {internal format, format, type} for an OptiFine format name; default RGBA8 (colortex0: RGBA16F, linear light). */
    private static int[] format(String name, boolean scene) {
        if (name == null) return scene ? new int[]{GL_RGBA16F, GL_RGBA, GL_FLOAT} : new int[]{GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE};
        return switch (name.toUpperCase(Locale.ROOT)) {
            case "R8" -> new int[]{GL_R8, GL_RED, GL_UNSIGNED_BYTE};
            case "RG8" -> new int[]{GL_RG8, GL_RG, GL_UNSIGNED_BYTE};
            case "RGB8" -> new int[]{GL_RGB8, GL_RGB, GL_UNSIGNED_BYTE};
            case "R16" -> new int[]{GL_R16, GL_RED, GL_UNSIGNED_SHORT};
            case "RG16" -> new int[]{GL_RG16, GL_RG, GL_UNSIGNED_SHORT};
            case "RGB16" -> new int[]{GL_RGB16, GL_RGB, GL_UNSIGNED_SHORT};
            case "RGBA16" -> new int[]{GL_RGBA16, GL_RGBA, GL_UNSIGNED_SHORT};
            case "R16F" -> new int[]{GL_R16F, GL_RED, GL_FLOAT};
            case "RG16F" -> new int[]{GL_RG16F, GL_RG, GL_FLOAT};
            case "RGB16F" -> new int[]{GL_RGB16F, GL_RGB, GL_FLOAT};
            case "RGBA16F" -> new int[]{GL_RGBA16F, GL_RGBA, GL_FLOAT};
            case "R32F" -> new int[]{GL_R32F, GL_RED, GL_FLOAT};
            case "RG32F" -> new int[]{GL_RG32F, GL_RG, GL_FLOAT};
            case "RGB32F" -> new int[]{GL_RGB32F, GL_RGB, GL_FLOAT};
            case "RGBA32F" -> new int[]{GL_RGBA32F, GL_RGBA, GL_FLOAT};
            case "R11F_G11F_B10F" -> new int[]{GL_R11F_G11F_B10F, GL_RGB, GL_FLOAT};
            case "RGB10_A2" -> new int[]{GL_RGB10_A2, GL_RGBA, GL_UNSIGNED_INT_2_10_10_10_REV};
            case "RGB5_A1" -> new int[]{GL_RGB5_A1, GL_RGBA, GL_UNSIGNED_BYTE};
            default -> scene ? new int[]{GL_RGBA16F, GL_RGBA, GL_FLOAT} : new int[]{GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE};
        };
    }

    private static void filter(int f) {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, f); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, f);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }

    private static void upload(int w, int h, ByteBuffer rgba) {
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
    }

    private static int makeNoise(byte[] png, int size) {
        if (png != null) { int t = image(png); if (t != 0) return t; }
        size = Math.max(16, Math.min(1024, size));
        ByteBuffer data = MemoryUtil.memAlloc(size * size * 4);
        java.util.Random r = new java.util.Random(1);
        for (int i = 0; i < size * size * 4; ++i) data.put((byte) r.nextInt(256));
        data.flip();
        int t = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, t);
        upload(size, size, data);
        MemoryUtil.memFree(data);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
        return t;
    }

    private static int image(byte[] png) {
        try {
            java.awt.image.BufferedImage im = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
            if (im == null) return 0;
            int w = im.getWidth(), h = im.getHeight();
            ByteBuffer data = MemoryUtil.memAlloc(w * h * 4);
            for (int y = h - 1; y >= 0; --y) for (int x = 0; x < w; ++x) {
                int c = im.getRGB(x, y);
                data.put((byte) (c >> 16)).put((byte) (c >> 8)).put((byte) c).put((byte) (c >>> 24));
            }
            data.flip();
            int t = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, t);
            upload(w, h, data);
            MemoryUtil.memFree(data);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
            return t;
        } catch (java.io.IOException e) { return 0; }
    }

    // ---- programs
    private static final String BLIT_VERTEX = """
            #version 330 core
            out vec2 uv;
            void main() {
                vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                uv = p;
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
            """;
    // Minecraft's framebuffer holds sRGB display values of SpectralGI's tonemap (ACES fit, see pathtrace.cu displayColor).
    // hdr 0: display-linear; 1: inverted tonemap (scene-referred, exposure applied); 2: input already linear HDR (offline);
    // 3: offline input tonemapped to display-linear.
    private static final String CAPTURE = """
            #version 330 core
            uniform sampler2D frame;
            uniform int hdr;
            in vec2 uv;
            out vec4 color;
            vec3 decode(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
            vec3 encode(vec3 c) { return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c)); }
            vec3 aces(vec3 x) { return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0); }
            vec3 inverse(vec3 y) {
                y = min(y, vec3(0.999));
                vec3 a = 2.43 * y - 2.51, b = 0.59 * y - 0.03, c = 0.14 * y;
                return max((-b - sqrt(max(b * b - 4.0 * a * c, 0.0))) / (2.0 * a), 0.0);
            }
            void main() {
                vec3 c = texture(frame, uv).rgb;
                if (hdr == 0) c = decode(c);
                else if (hdr == 1) c = inverse(decode(c));
                else if (hdr == 3) c = aces(c);
                else if (hdr == 5) c = encode(aces(c));          // 4: the display values as they are
                color = vec4(c, 1.0);
            }
            """;
    private static final String COPY = """
            #version 330 core
            uniform sampler2D image;
            uniform int encode;
            in vec2 uv;
            out vec4 color;
            vec3 srgb(vec3 c) { c = clamp(c, 0.0, 1.0); return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c)); }
            vec3 aces(vec3 x) { return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0); }
            void main() {
                vec3 c = texture(image, uv).rgb;
                if (encode == 2) c = aces(c);
                color = vec4(encode > 0 ? srgb(c) : c, 1.0);
            }
            """;

    // The pack's look at a strength: 0 = SpectralGI's frame, 1 = the pack's result, above 1 the difference exaggerated
    // (display-encoded values: equal steps look equal).
    private static final String BLEND = """
            #version 330 core
            uniform sampler2D base, styled;
            uniform float strength;
            in vec2 uv;
            out vec4 color;
            void main() {
                vec3 a = texture(base, uv).rgb, b = texture(styled, uv).rgb;
                color = vec4(clamp(a + strength * (b - a), 0.0, 1.0), 1.0);
            }
            """;

    private int link(String name, String vertex, String fragment) {
        int vs = compile(GL_VERTEX_SHADER, name + ".vsh", vertex), fs = compile(GL_FRAGMENT_SHADER, name + ".fsh", fragment);
        if (vs == 0 || fs == 0) { if (vs != 0) glDeleteShader(vs); if (fs != 0) glDeleteShader(fs); return 0; }
        int p = glCreateProgram();
        glAttachShader(p, vs); glAttachShader(p, fs);
        if (fragment.contains("sgi_FragData")) glBindFragDataLocation(p, 0, "sgi_FragData");
        glLinkProgram(p);
        glDeleteShader(vs); glDeleteShader(fs);
        if (glGetProgrami(p, GL_LINK_STATUS) == GL_FALSE) {
            LOG.warn("Shader pack {}: {} does not link: {}", pack == null ? "" : pack.name, name, glGetProgramInfoLog(p));
            glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    private int compile(int type, String name, String source) {
        int s = glCreateShader(type);
        glShaderSource(s, source);
        glCompileShader(s);
        if (glGetShaderi(s, GL_COMPILE_STATUS) == GL_FALSE) {
            String log = glGetShaderInfoLog(s);
            LOG.warn("Shader pack {}: {} does not compile: {}", pack == null ? "" : pack.name, name, log.length() > 2000 ? log.substring(0, 2000) : log);
            glDeleteShader(s);
            return 0;
        }
        return s;
    }

    private void destroyBuffers() {
        for (int b = 0; b < 16; ++b) for (int k = 0; k < 2; ++k) if (textures[b][k] != 0) { glDeleteTextures(textures[b][k]); textures[b][k] = 0; }
        if (finalTexture != 0) { glDeleteTextures(finalTexture); finalTexture = 0; }
        if (blendTexture != 0) { glDeleteTextures(blendTexture); blendTexture = 0; }
        width = height = 0;
    }

    private void destroy() {
        destroyBuffers();
        for (Program p : programs) if (p.id != 0) glDeleteProgram(p.id);
        if (capture != 0) glDeleteProgram(capture);
        if (copy != 0) glDeleteProgram(copy);
        if (blend != 0) glDeleteProgram(blend);
        glDeleteFramebuffers(fbo); glDeleteVertexArrays(vao); glDeleteBuffers(depthPbo);
        if (noise != 0) glDeleteTextures(noise);
        for (int t : custom.values()) glDeleteTextures(t);
    }
}
