package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.MinecraftClient;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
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
    static boolean enabled = Settings.flag("shaderPackOn", false);
    static String packName = Settings.text("shaderPack", "");
    /** Full tail (default): a composite pass may read buffers no running pass wrote - the pack's own G-buffer data. It sees
     *  them cleared, as the pack itself does where nothing was drawn, so the bloom, tonemap, grading and anti-aliasing
     *  passes that only consult a material mask run with the pack's look. false: such a pass and everything before it
     *  are left out (the rule before v0.1; config shaderPackFull). Passes that need shadow maps, or the output of a
     *  pass that is left out, never run. */
    static boolean fullTail = Settings.flag("shaderPackFull", true);
    /** Strength of the pack's look: 1 = as the pack draws it; above 1 its difference to SpectralGI's own picture is
     *  exaggerated, below 1 blended back (0 = SpectralGI's picture). Config shaderPackStrength, F7 More. */
    static volatile float strength = Settings.number("shaderPackStrength", 1f, 0f, 3f);
    // Offline renders: a per-job choice (OfflineSettings.shaderPack): the real-time pack (its instance is shared) or any
    // installed pack (its own instance, kept while jobs keep choosing it).
    private static ShaderPost active, offlineActive;
    private static String offlineLoaded = "";
    private static String loadedName = "", failure = "";
    private static int loadedDimension = Integer.MIN_VALUE;
    private static boolean failed;

    /** One line for the settings screen. */
    static String status() { return failed ? Lang.get("spectralgi.pack.status.failed", failure) : active == null ? "" : active.describe(true); }

    /** Forget the loaded pack (selection changed, resources reloaded). */
    static void reload() {
        if (active != null) active.destroy();
        if (offlineActive != null) offlineActive.destroy();
        active = null; offlineActive = null; loadedName = ""; offlineLoaded = ""; failed = false; failure = "";
    }

    private static final class Program {
        final ShaderPack.Pass pass; final int id; final Map<String, int[]> uniforms = new HashMap<>();   // name -> {location, type}
        final Set<String> samplers = new HashSet<>(); boolean unsupported; String why = "";
        Program(ShaderPack.Pass pass, int id) { this.pass = pass; this.id = id; }
    }

    private final ShaderPack pack;
    private final List<Program> programs = new ArrayList<>();
    private final List<Program> tail = new ArrayList<>();
    private List<Program> offlineTail = new ArrayList<>();
    private boolean hdrInput;
    /** How the tail expects its input: SCENE (it tonemaps: scene-referred linear), LINEAR (it only gamma-encodes:
     *  display-linear) or DISPLAY (neither: it runs after the pack's tonemap, on display-encoded values). */
    private enum Input { SCENE, LINEAR, DISPLAY }
    private Input input = Input.LINEAR;
    /** The colortex the frame goes into: the pack's scene colour buffer (0 for most, 3 for Complementary). */
    private int frameBuffer, offlineFrameBuffer;
    private Input offlineInput = Input.LINEAR;
    private String reason = "";                             // what stopped the pass before the tail (status line)
    private final boolean[] used = new boolean[16];           // buffers the tails read or write (only those get textures)
    private final int[][] textures = new int[16][2];
    private final int[] current = new int[16];
    private final Map<String, Integer> custom = new HashMap<>();
    private int noise, fbo, vao, capture, copy, blend, finalTexture, blendTexture, width, height;
    private final int[] captureUniforms = new int[3], copyUniforms = new int[2], blendUniforms = new int[3];
    /** The camera block of the offline render being processed (null: real time, or a render without one). */
    private float[] offlineCamera;
    private float offlineCenter = -1;                       // its depth at the image centre (depth of field focus), < 0: none
    private final int depthPbo; private boolean depthPending; private float centerDepth = .5f;
    private long start = System.nanoTime(), last = System.nanoTime();
    private int frameCounter;
    private final Matrix4f previousView = new Matrix4f(), previousProjection = new Matrix4f();
    private final Vector3f previousCamera = new Vector3f();
    private float eyeLight = 15, eyeSky = 15;

    private ShaderPost(ShaderPack pack) {
        this.pack = pack;
        for (ShaderPack.Pass p : pack.passes) {
            int id = link(p.name, p.vertex, p.fragment);
            if (id == 0) continue;
            Program prog = new Program(p, id);
            inspect(prog);
            programs.add(prog);
        }
        choose();
        vao = glGenVertexArrays();
        fbo = glGenFramebuffers();
        capture = link("capture", BLIT_VERTEX, CAPTURE);
        copy = link("copy", BLIT_VERTEX, COPY);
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
    private static final Set<String> DEPTH = Set.of("depthtex0", "depthtex1", "depthtex2", "gdepthtex");

    private void inspect(Program p) {
        int count = glGetProgrami(p.id, GL_ACTIVE_UNIFORMS);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer size = stack.mallocInt(1), type = stack.mallocInt(1);
            for (int i = 0; i < count; ++i) {
                String name = glGetActiveUniform(p.id, i, size, type);
                if (name.endsWith("[0]")) name = name.substring(0, name.length() - 3);
                int t = type.get(0);
                p.uniforms.put(name, new int[]{glGetUniformLocation(p.id, name), t});
                boolean sampler = t == GL_SAMPLER_2D || t == GL_SAMPLER_2D_SHADOW || t == GL_SAMPLER_3D || t == GL_SAMPLER_1D
                        || t == GL_INT_SAMPLER_2D || t == GL_UNSIGNED_INT_SAMPLER_2D || t == GL_SAMPLER_2D_RECT;
                boolean image = t >= 0x904C && t <= 0x906A;          // GL_IMAGE_1D .. GL_UNSIGNED_INT_IMAGE_2D_MULTISAMPLE_ARRAY
                if (image) { p.unsupported = true; p.why = "image " + name; }
                if (!sampler) continue;
                p.samplers.add(name);
                if (ShaderPack.colortex(name) < 0 && !DEPTH.contains(name) && !name.equals("noisetex") && !pack.customTextures.containsKey(name)) {
                    p.unsupported = true;
                    p.why = name.startsWith("shadow") ? "shadow maps (" + name + ")" : "sampler " + name;
                }
            }
        }
    }

    private static final int[] FRAME_ORDER = {0, 3, 1, 2, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    private void choose() {
        int n = programs.size();
        String[] reason = {""};
        // the frame buffer: whichever colortex lets the longest tail run (packs keep their scene colour in different
        // buffers after their lighting), then the one that leaves the fewest reads of buffers nothing wrote; 0 and then 3
        // win ties
        int[] choice = pick(false, reason);
        frameBuffer = choice[1];
        for (int i = choice[0]; i < n; ++i) tail.add(programs.get(i));
        finishChoice(choice[0], reason[0]);
    }

    /** {first pass of the tail, frame buffer}; reason[0]: what stopped the pass before the tail with the frame in colortex0. */
    private int[] pick(boolean noDepth, String[] reason) {
        int n = programs.size(), start = n, buffer = 0, foreign = Integer.MAX_VALUE;
        for (int f : FRAME_ORDER) {
            String[] why = {""};
            int[] reads = {0};
            int s = tailStart(f, why, noDepth, reads);
            if (s < start || (s == start && s < n && reads[0] < foreign)) { start = s; buffer = f; foreign = reads[0]; }
            if (f == 0) reason[0] = why[0];
        }
        return new int[]{start, buffer};
    }

    /** Earliest pass the tail can start at when the frame is in colortex f (n: none); why[0]: what stopped the pass before. */
    private int tailStart(int f, String[] why, boolean noDepth, int[] foreign) {
        int n = programs.size(), start = n;
        for (int s = 0; s < n && start == n; ++s) {
            int reads = 0;
            Set<Integer> produced = new HashSet<>(Set.of(f)), persistentWritten = new HashSet<>(), leftOut = new HashSet<>();
            // what the composite passes before the tail would have written: intermediate results of the pack's own chain
            // (volumetric light, reflections), not G-buffer data - a pass that reads one of them cannot run without them
            for (int i = 0; i < s; ++i) for (int b : programs.get(i).pass.drawBuffers) leftOut.add(b);
            for (int i = s; i < n; ++i) for (int b : programs.get(i).pass.drawBuffers) if (b < 16 && pack.persistent[b]) persistentWritten.add(b);
            boolean ok = true;
            for (int i = s; i < n && ok; ++i) {
                Program p = programs.get(i);
                if (p.unsupported) { ok = false; why[0] = p.pass.name + ": " + p.why; break; }
                if (noDepth && p.samplers.stream().anyMatch(DEPTH::contains)) { ok = false; why[0] = p.pass.name + " reads depth"; break; }
                for (String smp : p.samplers) {
                    int b = ShaderPack.colortex(smp);
                    if (b < 0 || produced.contains(b) || persistentWritten.contains(b)) continue;
                    if (fullTail && !leftOut.contains(b)) { ++reads; continue; }          // read cleared (see fullTail)
                    ok = false;
                    why[0] = p.pass.name + " reads colortex" + b + (leftOut.contains(b) ? " (written by a pass that is left out)" : " (the pack's G-buffer data)");
                    break;
                }
                for (int b : p.pass.drawBuffers) produced.add(b);
            }
            if (ok) { start = s; foreign[0] = reads; }
        }
        return start;
    }

    private void finishChoice(int start, String reason) {
        int n = programs.size();
        // offline renders have no depth buffer: their own tail (same rules, no depth readers), with its own frame buffer
        // (renders that come with their depth AOV use the real-time tail, processImage)
        int[] offlineChoice = pick(true, new String[]{""});
        int offlineStart = offlineChoice[0];
        offlineFrameBuffer = offlineChoice[1];
        offlineTail = new ArrayList<>(programs.subList(offlineStart, n));
        offlineInput = inputOf(offlineTail);
        used[frameBuffer] = true; used[offlineFrameBuffer] = true;
        for (Program p : offlineTail) {
            for (int b : p.pass.drawBuffers) if (b < 16) used[b] = true;
            for (String smp : p.samplers) { int b = ShaderPack.colortex(smp); if (b >= 0) used[b] = true; }
        }
        for (Program p : tail) {
            for (int b : p.pass.drawBuffers) if (b < 16) used[b] = true;
            for (String smp : p.samplers) { int b = ShaderPack.colortex(smp); if (b >= 0) used[b] = true; }
        }
        input = inputOf(tail);
        hdrInput = input == Input.SCENE;
        this.reason = reason;
        SpectralClient.LOG.info("Shader pack {}: {}{}", pack.name, describe(false), reason.isEmpty() ? "" : "; first pass left out: " + reason);
        for (String note : pack.notes) SpectralClient.LOG.info("Shader pack {}: {}", pack.name, note);
        for (Program p : programs) SpectralClient.LOG.info("Shader pack {}: {} writes {} reads {}{}", pack.name, p.pass.name,
                java.util.Arrays.toString(p.pass.drawBuffers), p.samplers, p.unsupported ? " (" + p.why + ")" : "");
        SpectralClient.LOG.info("Shader pack {}: offline renders run the same passes with their depth AOV; without it {}", pack.name,
                offlineTail.isEmpty() ? "nothing (every usable tail needs depth)" : offlineTail.get(0).pass.name + ".." + offlineTail.get(offlineTail.size() - 1).pass.name);
    }

    /** One line for the settings screen (localized) or the log (English): which passes run on what input. */
    private String describe(boolean localized) {
        java.util.function.BiFunction<String, Object[], String> t = (key, args) -> localized ? Lang.get(key, args) : Lang.english(key, args);
        Object[] none = {};
        String head = pack.kind == ShaderPack.Kind.PATH_TRACED ? t.apply("spectralgi.pack.status.ptgi", none) : "";
        if (tail.isEmpty()) return head + t.apply("spectralgi.pack.status.none", none) + (reason.isEmpty() ? "" : " (" + reason + ")");
        String range = tail.get(0).pass.name + (tail.size() > 1 ? ".." + tail.get(tail.size() - 1).pass.name : "");
        String in = t.apply(input == Input.SCENE ? "spectralgi.pack.input.scene" : input == Input.LINEAR ? "spectralgi.pack.input.linear" : "spectralgi.pack.input.display", none);
        return head + t.apply("spectralgi.pack.status.runs", new Object[]{range, tail.size(), programs.size(), "colortex" + frameBuffer, in});
    }

    /** What a tail expects as its input, from its live code: a tonemap -> scene-referred; only a gamma encode ->
     *  display-linear; neither -> display-encoded values (it runs after the pack's own tonemap). */
    private static Input inputOf(List<Program> list) {
        String code = String.join("\n", list.stream().map(p -> p.pass.active.toLowerCase(Locale.ROOT)).toList());
        if (code.matches("(?s).*(tonemap|aces|uncharted|reinhard|filmic|lottes|hable|agx).*")) return Input.SCENE;
        if (code.matches("(?s).*(1\\.0\\s*/\\s*2\\.2|1\\s*/\\s*2\\.2|0\\.4545|lineartosrgb|tosrgb|srgb_encode|gamma).*")) return Input.LINEAR;
        return Input.DISPLAY;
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
                active = new ShaderPost(pack);
                loadedName = packName; loadedDimension = dimension;
            }
            if (active.tail.isEmpty()) return;
            var fb = client.getFramebuffer();
            active.run(fb.fbo, fb.getColorAttachment(), fb.getDepthAttachment(), fb.textureWidth, fb.textureHeight, true, active.tail);
        } catch (Exception | LinkageError e) {
            failed = true;
            failure = String.valueOf(e.getMessage());
            SpectralClient.LOG.error("Shader pack {} failed", packName, e);
            if (client.player != null) client.player.sendMessage(Lang.text("spectralgi.pack.message", status()), false);
        }
    }

    /** RenderQueue.PostHook: a finished photo through the job's pack (pack: a name, or OfflineSettings.PACK_REALTIME for
     *  the real-time pack) on the render thread -> final-post.png (the render goes on meanwhile). Nothing is written when
     *  there is no such pack or it has nothing that works without depth. */
    static void offlineImage(java.nio.file.Path file, int w, int h, float[] rgb, float exposure, String pack, RenderQueue.PostView view) {
        String name = pack.equals(OfflineSettings.PACK_REALTIME) ? (enabled ? packName : "") : pack;
        if (name.isEmpty()) return;
        float[] scaled = new float[w * h * 3];
        for (int i = 0; i < scaled.length; ++i) scaled[i] = Math.max(0, rgb[i]) * exposure;
        MinecraftClient.getInstance().execute(() -> {
            try {
                int[] out = processImage(scaled, w, h, name, view == null ? null : view.depth(), view == null ? null : view.camera());
                if (out == null) return;
                java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
                img.setRGB(0, 0, w, h, out, 0, w);
                javax.imageio.ImageIO.write(img, "png", file.toFile());
                SpectralClient.LOG.info("Shader pack {}: wrote {}", name, file);
            } catch (Exception | LinkageError e) {
                SpectralClient.LOG.warn("Shader pack {}: offline post-processing failed", name, e);
            }
        });
    }

    /** Offline: the pack's tail (without depth readers) on a linear HDR image (exposure applied: 1 = white), written to an
     *  sRGB RGBA8 image with the pack `name`. Render thread only. Returns null if it has nothing to run. */
    static int[] processImage(float[] rgb, int w, int h, String name) throws Exception { return processImage(rgb, w, h, name, null, null); }

    /** Near and far plane of the depth buffer and projection offline renders give the pack (blocks). */
    private static final float OFFLINE_NEAR = .05f, OFFLINE_FAR = 256f;

    /** As above with the render's view: depth = view depth of the first surface per pixel (blocks along the camera axis,
     *  renderer row order, 0 = sky) becomes the pack's depth buffer, so the passes that read depth (depth of field, fog,
     *  temporal anti-aliasing and whatever shares a program with them: often the tonemap) run as in the game; camera =
     *  the frame's camera block (CameraFrame layout) gives the pack its matrices, sun, time and weather. Either may be
     *  null: without depth only the passes that need none run, without a camera the uniforms keep the game's state. */
    static int[] processImage(float[] rgb, int w, int h, String name, float[] depth, float[] camera) throws Exception {
        if (name.isEmpty()) return null;
        ShaderPost post;
        if (active != null && loadedName.equals(name)) post = active;          // the real-time instance
        else {
            if (offlineActive == null || !offlineLoaded.equals(name)) {
                if (offlineActive != null) offlineActive.destroy();
                offlineActive = null; offlineLoaded = "";
                offlineActive = new ShaderPost(ShaderPack.load(name, 0));
                offlineLoaded = name;
            }
            post = offlineActive;
        }
        final boolean withDepth = depth != null && depth.length >= w * h && !post.tail.isEmpty();
        if (withDepth ? post.tail.isEmpty() : post.offlineTail.isEmpty()) return null;
        int[] saved = post.saveState();
        int[] store = clientPixelStore();   // client-memory upload and readback below (see PIXEL_STORE)
        SpectralClient.LOG.info("Shader pack {}: offline post-process {}x{} (GL pixel store found: {})", name, w, h, java.util.Arrays.toString(store));
        int source = glGenTextures(), target = glGenTextures(), targetFbo = glGenFramebuffers(), depthTexture = withDepth ? glGenTextures() : 0;
        post.offlineCamera = camera;
        try {
            if (withDepth) {
                // hardware depth of a perspective projection with OFFLINE_NEAR / OFFLINE_FAR (the matrices uniforms() gives)
                FloatBuffer d = MemoryUtil.memAllocFloat(w * h);
                final float n = OFFLINE_NEAR, f = OFFLINE_FAR;
                for (int i = 0; i < w * h; ++i) {
                    float z = depth[i];
                    d.put(i, z > 0 ? Math.clamp(.5f + .5f * ((f + n) / (f - n) - 2 * f * n / ((f - n) * Math.max(z, n))), 0f, 1f) : 1f);
                }
                post.offlineCenter = d.get((h / 2) * w + w / 2);
                glBindTexture(GL_TEXTURE_2D, depthTexture);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, w, h, 0, GL_RED, GL_FLOAT, d);
                MemoryUtil.memFree(d);
                filter(GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            }
            FloatBuffer data = MemoryUtil.memAllocFloat(w * h * 3);
            data.put(rgb, 0, w * h * 3);                     // renderer row order = GL's (bottom up)
            data.flip();
            glBindTexture(GL_TEXTURE_2D, source);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB32F, w, h, 0, GL_RGB, GL_FLOAT, data);
            MemoryUtil.memFree(data);
            filter(GL_LINEAR);
            glBindTexture(GL_TEXTURE_2D, target);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
            filter(GL_NEAREST);
            glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0);
            post.runOffline(source, depthTexture, targetFbo, w, h);
            ByteBuffer pixels = MemoryUtil.memAlloc(w * h * 4);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, targetFbo);
            glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            int[] out = new int[w * h];
            for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                int k = 4 * ((h - 1 - y) * w + x);
                out[y * w + x] = (pixels.get(k) & 255) << 16 | (pixels.get(k + 1) & 255) << 8 | (pixels.get(k + 2) & 255);
            }
            MemoryUtil.memFree(pixels);
            return out;
        } finally {
            post.offlineCamera = null; post.offlineCenter = -1;
            glDeleteFramebuffers(targetFbo); glDeleteTextures(source); glDeleteTextures(target);
            if (depthTexture != 0) glDeleteTextures(depthTexture);
            post.restoreState(saved);
            restorePixelStore(store);   // after restoreState (it rebinds the pack buffer it saved: the same one)
        }
    }

    /** depthTexture != 0: the real-time tail with that depth buffer; 0: the tail that needs no depth. */
    private void runOffline(int source, int depthTexture, int targetFbo, int w, int h) {
        final List<Program> list = depthTexture != 0 ? tail : offlineTail;
        final int buffer = depthTexture != 0 ? frameBuffer : offlineFrameBuffer;
        final Input mode = depthTexture != 0 ? input : offlineInput;
        ensure(w, h);
        glDisable(GL_DEPTH_TEST); glDisable(GL_BLEND); glDisable(GL_CULL_FACE); glDisable(GL_SCISSOR_TEST);
        glDepthMask(false); glColorMask(true, true, true, true);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        attach(new int[]{buffer}, false);
        glViewport(0, 0, w, h);
        glUseProgram(capture);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, source);
        glUniform1i(captureUniforms[0], 0);
        glUniform1i(captureUniforms[1], mode == Input.SCENE ? 2 : mode == Input.LINEAR ? 3 : 5);   // input: linear HDR
        glBindVertexArray(vao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        current[buffer] ^= 1;
        clearBuffers(true, buffer);
        final boolean blended = Math.abs(strength - 1f) > .005f && blend != 0;
        passes(list, depthTexture, blended ? 0 : targetFbo, w, h, buffer, mode);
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
            drawBlend(blendTexture, finalTexture, w, h);
        }
    }

    /** base + strength x (styled - base) into the bound framebuffer (display-encoded values, clamped). */
    private void drawBlend(int base, int styled, int w, int h) {
        glViewport(0, 0, w, h);
        glUseProgram(blend);
        glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, styled);
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, base);
        glUniform1i(blendUniforms[0], 0); glUniform1i(blendUniforms[1], 1); glUniform1f(blendUniforms[2], strength);
        glBindVertexArray(vao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    private void run(int mainFbo, int mainColor, int mainDepth, int w, int h, boolean live, List<Program> list) {
        int[] saved = saveState();
        try {
            ensure(w, h);
            glDisable(GL_DEPTH_TEST); glDisable(GL_BLEND); glDisable(GL_CULL_FACE); glDisable(GL_SCISSOR_TEST);
            glDepthMask(false); glColorMask(true, true, true, true);
            readCenterDepth(mainFbo, w, h);
            // colortex0 <- the frame, linear (scene-referred if the tail tonemaps)
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            attach(new int[]{frameBuffer}, false);
            glViewport(0, 0, w, h);
            glUseProgram(capture);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, mainColor);
            glUniform1i(captureUniforms[0], 0);
            glUniform1i(captureUniforms[1], input == Input.SCENE ? 1 : input == Input.LINEAR ? 0 : 4);
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            current[frameBuffer] ^= 1;
            clearBuffers(false, frameBuffer);
            passes(list, mainDepth, 0, w, h, frameBuffer, input);
            // the pack's look at the chosen strength: blended with (or extrapolated from) the frame as SpectralGI drew it
            int result = finalTexture;
            if (Math.abs(strength - 1f) > .005f && blend != 0) {
                glBindFramebuffer(GL_FRAMEBUFFER, fbo);
                target(blendTexture);
                drawBlend(mainColor, finalTexture, w, h);
                result = blendTexture;
            }
            // the result back into Minecraft's framebuffer (colour only)
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            target(result);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mainFbo);
            glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        } finally {
            restoreState(saved);
        }
        ++frameCounter;
    }

    /** The tail; the last image goes to finalTexture (target 0) or to targetFbo (offline). */
    private void passes(List<Program> list, int depth, int targetFbo, int w, int h, int frame, Input mode) {
        Uniforms u = uniforms(w, h);
        boolean finalRan = false;
        for (Program p : list) {
            boolean isFinal = p.pass.isFinal;
            if (isFinal) {
                if (targetFbo != 0) glBindFramebuffer(GL_FRAMEBUFFER, targetFbo);
                else { glBindFramebuffer(GL_FRAMEBUFFER, fbo); target(finalTexture); }
                glViewport(0, 0, w, h);
            } else {
                glBindFramebuffer(GL_FRAMEBUFFER, fbo);
                attach(p.pass.drawBuffers, true);
                int vw = Math.max(1, Math.round(w * p.pass.scale)), vh = Math.max(1, Math.round(h * p.pass.scale));
                glViewport(Math.round(w * p.pass.offsetX), Math.round(h * p.pass.offsetY), vw, vh);
            }
            glUseProgram(p.id);
            bind(p, depth);
            u.apply(p);
            glBindVertexArray(vao);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            if (isFinal) { finalRan = true; continue; }
            for (int b : p.pass.drawBuffers) if (b < 16) {
                current[b] ^= 1;
                if (pack.mipmapped[b]) { glBindTexture(GL_TEXTURE_2D, textures[b][current[b]]); glGenerateMipmap(GL_TEXTURE_2D); }
            }
        }
        if (!finalRan) {
            // no final program: colortex0 goes out as OptiFine does it (as it is), encoded for the 8-bit target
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

    private void bind(Program p, int depth) {
        int unit = 0;
        for (String s : p.samplers) {
            int[] loc = p.uniforms.get(s);
            int b = ShaderPack.colortex(s), tex;
            if (b >= 0) tex = textures[b][current[b]];
            else if (DEPTH.contains(s)) tex = depth;
            else if (s.equals("noisetex")) tex = noise;
            else tex = custom.getOrDefault(s, 0);
            glActiveTexture(GL_TEXTURE0 + unit);
            glBindTexture(GL_TEXTURE_2D, tex);
            if (loc != null) glUniform1i(loc[0], unit);
            ++unit;
        }
        glActiveTexture(GL_TEXTURE0);
    }

    // ---- uniforms (OptiFine names), set by the type the program declares
    private final class Uniforms {
        final Map<String, float[]> values = new HashMap<>();
        void put(String name, float... v) { values.put(name, v); }
        void put(String name, Matrix4f m) { float[] a = new float[16]; m.get(a); values.put(name, a); }
        void apply(Program p) {
            for (var e : p.uniforms.entrySet()) {
                float[] v = values.get(e.getKey());
                if (v == null) continue;
                int loc = e.getValue()[0], type = e.getValue()[1];
                switch (type) {
                    case GL_FLOAT -> glUniform1f(loc, v[0]);
                    case GL_INT, GL_BOOL -> glUniform1i(loc, Math.round(v[0]));
                    case GL_FLOAT_VEC2 -> glUniform2f(loc, v[0], v.length > 1 ? v[1] : 0);
                    case GL_INT_VEC2 -> glUniform2i(loc, Math.round(v[0]), Math.round(v.length > 1 ? v[1] : 0));
                    case GL_FLOAT_VEC3 -> glUniform3f(loc, v[0], v.length > 1 ? v[1] : 0, v.length > 2 ? v[2] : 0);
                    case GL_INT_VEC3 -> glUniform3i(loc, Math.round(v[0]), Math.round(v.length > 1 ? v[1] : 0), Math.round(v.length > 2 ? v[2] : 0));
                    case GL_FLOAT_VEC4 -> glUniform4f(loc, v[0], v.length > 1 ? v[1] : 0, v.length > 2 ? v[2] : 0, v.length > 3 ? v[3] : 1);
                    case GL_FLOAT_MAT4 -> { if (v.length == 16) glUniformMatrix4fv(loc, false, v); }
                    case GL_FLOAT_MAT3 -> { if (v.length == 16) glUniformMatrix3fv(loc, false, new float[]{v[0], v[1], v[2], v[4], v[5], v[6], v[8], v[9], v[10]}); }
                    default -> {}
                }
            }
        }
    }

    private static float encode(float linear) {
        float c = Math.clamp(linear, 0f, 1f);
        return c <= .0031308f ? c * 12.92f : 1.055f * (float) Math.pow(c, 1 / 2.4) - .055f;
    }

    private Uniforms uniforms(int w, int h) {
        Uniforms u = new Uniforms();
        MinecraftClient client = MinecraftClient.getInstance();
        long now = System.nanoTime();
        float frameTime = Math.min(1f, (now - last) * 1e-9f); last = now;
        u.put("viewWidth", w); u.put("viewHeight", h); u.put("aspectRatio", (float) w / h);
        u.put("frameTimeCounter", (float) (((now - start) * 1e-9) % 3600.0)); u.put("frameTime", frameTime);
        u.put("frameCounter", frameCounter % 720720);
        Matrix4f view = new Matrix4f(SpectralClient.lastView), projection = new Matrix4f(SpectralClient.lastProjection);
        final float[] oc = offlineCamera;
        if (oc != null) {
            // an offline render: the frame's own camera (axes as rows: x right, y up, z towards the viewer)
            view.set(oc[6], oc[9], -oc[3], 0f, oc[7], oc[10], -oc[4], 0f, oc[8], oc[11], -oc[5], 0f, 0f, 0f, 0f, 1f);
            projection.setPerspective(2f * (float) Math.atan(oc[12]), oc[13] > 0 ? oc[13] : (float) w / h, OFFLINE_NEAR, OFFLINE_FAR);
        }
        float m22 = projection.m22(), m32 = projection.m32();
        float near = Math.abs(m22 + 1) > 1e-6f ? m32 / (m22 - 1) : .05f, far = Math.abs(m22 + 1) > 1e-6f ? m32 / (m22 + 1) : 1000f;
        u.put("near", Math.abs(near)); u.put("far", Math.abs(far));
        u.put("gbufferModelView", view); u.put("gbufferModelViewInverse", new Matrix4f(view).invert());
        u.put("gbufferProjection", projection); u.put("gbufferProjectionInverse", new Matrix4f(projection).invert());
        u.put("gbufferPreviousModelView", previousView); u.put("gbufferPreviousProjection", previousProjection);
        Matrix4f identity = new Matrix4f();
        u.put("shadowModelView", identity); u.put("shadowModelViewInverse", identity); u.put("shadowProjection", identity); u.put("shadowProjectionInverse", identity);
        if (oc != null) {
            // sun, time and weather of the captured frame (CameraFrame: [14..16] direction to the sun, [25] rain, [19] under water)
            float cosA = (float) Math.copySign(Math.sqrt(oc[15] * oc[15] + oc[16] * oc[16]), oc[15]);
            float skyAngle = (float) (Math.atan2(-oc[14], cosA) / (2 * Math.PI));
            skyAngle -= (float) Math.floor(skyAngle);
            float sunAngle = skyAngle < .75f ? skyAngle + .25f : skyAngle - .75f;
            u.put("sunAngle", sunAngle); u.put("shadowAngle", sunAngle > .5f ? sunAngle - .5f : sunAngle);
            u.put("worldTime", (float) Math.floorMod(Math.round(skyAngle * 24000f) + 6000L, 24000L)); u.put("worldDay", 0f);
            u.put("rainStrength", oc[25]); u.put("wetness", oc[25]); u.put("thunderStrength", 0f);
            Vector4f sun = new Vector4f(oc[14] * 100f, oc[15] * 100f, oc[16] * 100f, 0f);
            Vector4f sunView = view.transform(new Vector4f(sun)), moonView = view.transform(new Vector4f(-sun.x, -sun.y, -sun.z, 0f));
            Vector4f up = view.transform(new Vector4f(0f, 100f, 0f, 0f));
            u.put("sunPosition", sunView.x, sunView.y, sunView.z); u.put("moonPosition", moonView.x, moonView.y, moonView.z);
            Vector4f key = sun.y >= 0 ? sunView : moonView;
            u.put("shadowLightPosition", key.x, key.y, key.z); u.put("upPosition", up.x, up.y, up.z);
            u.put("cameraPosition", oc[0], oc[1], oc[2]); u.put("previousCameraPosition", oc[0], oc[1], oc[2]); u.put("eyeAltitude", oc[1]);
            // (never "in water" for the pack: the path tracer has rendered the water as a medium already, and a pack's own
            // under-water fog on top of it absorbed the light twice - Complementary turned an under-water render near black)
            u.put("isEyeInWater", 0);
            float skyLight = oc[19] > .5f ? 8 : 15;
            u.put("eyeBrightness", 0f, skyLight * 16); u.put("eyeBrightnessSmooth", 0f, skyLight * 16);
            u.put("screenBrightness", .5f); u.put("nightVision", 0f); u.put("blindness", 0f); u.put("hideGUI", 1);
            // (sRGB-encoded like the game's fog and sky colours)
            float[] sky = {encode(oc[20]), encode(oc[21]), encode(oc[22])};
            u.put("skyColor", sky[0], sky[1], sky[2]); u.put("fogColor", sky[0], sky[1], sky[2]);
            u.put("fogStart", OFFLINE_FAR * .75f); u.put("fogEnd", OFFLINE_FAR);
            u.put("sgi_Fog.color", sky[0], sky[1], sky[2], 1f); u.put("sgi_Fog.start", OFFLINE_FAR * .75f); u.put("sgi_Fog.end", OFFLINE_FAR);
            u.put("sgi_Fog.density", 1f); u.put("sgi_Fog.scale", 1f / (OFFLINE_FAR * .25f));
            previousView.set(view); previousProjection.set(projection);
            u.put("gbufferPreviousModelView", view); u.put("gbufferPreviousProjection", projection);
        } else if (client.world != null && client.gameRenderer != null) {
            var camera = client.gameRenderer.getCamera();
            var pos = camera.getPos();
            Vector3f cam = new Vector3f((float) pos.x, (float) pos.y, (float) pos.z);
            u.put("cameraPosition", cam.x, cam.y, cam.z);
            u.put("previousCameraPosition", previousCamera.x, previousCamera.y, previousCamera.z);
            previousCamera.set(cam);
            u.put("eyeAltitude", cam.y);
            float tick = client.getRenderTickCounter().getTickDelta(false);
            long time = client.world.getTimeOfDay();
            u.put("worldTime", (float) Math.floorMod(time, 24000L)); u.put("worldDay", (float) Math.floorDiv(time, 24000L));
            u.put("moonPhase", (float) client.world.getMoonPhase());
            float skyAngle = client.world.getSkyAngle(tick);
            float sunAngle = skyAngle < .75f ? skyAngle + .25f : skyAngle - .75f;
            u.put("sunAngle", sunAngle); u.put("shadowAngle", sunAngle > .5f ? sunAngle - .5f : sunAngle);
            float rain = client.world.getRainGradient(tick);
            u.put("rainStrength", rain); u.put("wetness", rain); u.put("thunderStrength", client.world.getThunderGradient(tick));
            // the sun's path: Minecraft rotates it about the z axis, tilted towards +z like the traced sun (CameraFrame)
            double a = skyAngle * Math.PI * 2, tilt = CameraFrame.skyTiltRadians(client.world);
            Vector4f sun = new Vector4f((float) -Math.sin(a) * 100f, (float) (Math.cos(a) * Math.cos(tilt)) * 100f,
                    (float) (Math.cos(a) * Math.sin(tilt)) * 100f, 0f);
            Vector4f sunView = view.transform(new Vector4f(sun)), moonView = view.transform(new Vector4f(-sun.x, -sun.y, -sun.z, 0f));
            Vector4f up = view.transform(new Vector4f(0f, 100f, 0f, 0f));
            u.put("sunPosition", sunView.x, sunView.y, sunView.z); u.put("moonPosition", moonView.x, moonView.y, moonView.z);
            Vector4f key = sun.y >= 0 ? sunView : moonView;
            u.put("shadowLightPosition", key.x, key.y, key.z); u.put("upPosition", up.x, up.y, up.z);
            var submersion = camera.getSubmersionType();
            // water: 0, see the offline branch (the traced frame already contains the water as a medium)
            u.put("isEyeInWater", submersion == net.minecraft.block.enums.CameraSubmersionType.LAVA ? 2
                    : submersion == net.minecraft.block.enums.CameraSubmersionType.POWDER_SNOW ? 3 : 0);
            var eye = camera.getBlockPos();
            float block = client.world.getLightLevel(net.minecraft.world.LightType.BLOCK, eye), sky = client.world.getLightLevel(net.minecraft.world.LightType.SKY, eye);
            float k = 1 - (float) Math.exp(-frameTime * 2);
            eyeLight += (block - eyeLight) * k; eyeSky += (sky - eyeSky) * k;
            u.put("eyeBrightness", block * 16, sky * 16); u.put("eyeBrightnessSmooth", eyeLight * 16, eyeSky * 16);
            var player = client.player;
            if (player != null) {
                u.put("nightVision", player.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.NIGHT_VISION) ? 1f : 0f);
                u.put("blindness", player.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.BLINDNESS) ? 1f : 0f);
            }
            u.put("screenBrightness", client.options.getGamma().getValue().floatValue());
            float[] fog = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
            u.put("fogColor", fog[0], fog[1], fog[2]);
            var skyColor = client.world.getSkyColor(pos, tick);
            u.put("skyColor", (float) skyColor.x, (float) skyColor.y, (float) skyColor.z);
            u.put("fogStart", com.mojang.blaze3d.systems.RenderSystem.getShaderFogStart());
            u.put("fogEnd", com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd());
            float fs = com.mojang.blaze3d.systems.RenderSystem.getShaderFogStart(), fe = com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd();
            u.put("sgi_Fog.color", fog[0], fog[1], fog[2], fog.length > 3 ? fog[3] : 1f); u.put("sgi_Fog.start", fs); u.put("sgi_Fog.end", fe);
            u.put("sgi_Fog.density", 1f); u.put("sgi_Fog.scale", fe > fs ? 1f / (fe - fs) : 0f);
            u.put("hideGUI", client.options.hudHidden ? 1 : 0);
        }
        u.put("centerDepthSmooth", offlineCenter >= 0 ? offlineCenter : centerDepth);
        previousView.set(view); previousProjection.set(projection);
        return u;
    }

    /** Depth at the screen centre, read back one frame late (no stall), smoothed: DOF focus. */
    private void readCenterDepth(int mainFbo, int w, int h) {
        int[] store = clientPixelStore();   // no skips: the pixel goes to offset 0 of our buffer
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
        } finally { restorePixelStore(store); }
    }

    // ---- buffers
    private void ensure(int w, int h) {
        if (w == width && h == height && finalTexture != 0) return;
        destroyBuffers();
        width = w; height = h;
        int[] store = clientPixelStore();   // null data must not read from a bound unpack buffer
        try { allocate(w, h); } finally { restorePixelStore(store); }
        // new buffers start cleared, persistent ones included
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        for (int b = 0; b < 16; ++b) for (int k = 0; k < 2; ++k) if (used[b]) { target(textures[b][k]); clearTo(b); }
    }
    private void allocate(int w, int h) {
        for (int b = 0; b < 16; ++b) for (int k = 0; k < 2; ++k) {
            if (!used[b]) continue;
            int t = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, t);
            int[] f = format(pack.formats[b], b == 0);
            glTexImage2D(GL_TEXTURE_2D, 0, f[0], w, h, 0, f[1], f[2], (ByteBuffer) null);
            if (pack.mipmapped[b]) { glGenerateMipmap(GL_TEXTURE_2D); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR); }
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
            target(textures[b][current[b]]); clearTo(b);
        }
    }

    private void clearTo(int b) {
        float[] c = pack.clearColors[b] != null ? pack.clearColors[b] : b == 1 ? new float[]{1, 1, 1, 1} : new float[]{0, 0, 0, 0};
        glViewport(0, 0, width, height);
        glClearColor(c[0], c[1], c[2], c[3]);
        glClear(GL_COLOR_BUFFER_BIT);
    }

    /** A pass writes the alternate texture of each of its buffers (ping-pong; the caller flips them afterwards). */
    private void attach(int[] buffers, boolean unused) {
        int[] draw = new int[buffers.length];
        for (int i = 0; i < buffers.length; ++i) {
            int b = Math.min(15, buffers[i]);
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

    // Client-memory pixel transfers need: no pixel buffer bound (the Presenter keeps a persistent unpack buffer; a bound one
    // turns our pointers into buffer offsets), tightly packed rows and no skips. Vanilla's texture uploads leave
    // UNPACK_ROW_LENGTH / SKIP_PIXELS / SKIP_ROWS set: with a stale row length the driver reads far past our buffer (an
    // access violation in nvoglv64.dll killed the game in the title-screen queue's first offline post-process).
    private static final int[] PIXEL_STORE = {GL_PIXEL_UNPACK_BUFFER_BINDING, GL_PIXEL_PACK_BUFFER_BINDING,
            GL_UNPACK_ALIGNMENT, GL_UNPACK_ROW_LENGTH, GL_UNPACK_SKIP_PIXELS, GL_UNPACK_SKIP_ROWS, GL_UNPACK_IMAGE_HEIGHT,
            GL_UNPACK_SKIP_IMAGES, GL_UNPACK_SWAP_BYTES, GL_PACK_ALIGNMENT, GL_PACK_ROW_LENGTH, GL_PACK_SKIP_PIXELS,
            GL_PACK_SKIP_ROWS, GL_PACK_SWAP_BYTES};
    /** Sets the client-memory transfer state; returns the previous one for {@link #restorePixelStore}. */
    static int[] clientPixelStore() {
        int[] s = new int[PIXEL_STORE.length];
        for (int i = 0; i < s.length; ++i) s[i] = glGetInteger(PIXEL_STORE[i]);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0); glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        for (int i = 2; i < s.length; ++i) glPixelStorei(PIXEL_STORE[i], PIXEL_STORE[i] == GL_UNPACK_ALIGNMENT || PIXEL_STORE[i] == GL_PACK_ALIGNMENT ? 1 : 0);
        return s;
    }
    static void restorePixelStore(int[] s) {
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, s[0]); glBindBuffer(GL_PIXEL_PACK_BUFFER, s[1]);
        for (int i = 2; i < s.length; ++i) glPixelStorei(PIXEL_STORE[i], s[i]);
    }
    private static void upload(int w, int h, ByteBuffer rgba) {
        int[] store = clientPixelStore();
        try { glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba); }
        finally { restorePixelStore(store); }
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
            SpectralClient.LOG.warn("Shader pack {}: {} does not link: {}", pack == null ? "" : pack.name, name, glGetProgramInfoLog(p));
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
            SpectralClient.LOG.warn("Shader pack {}: {} does not compile: {}", pack == null ? "" : pack.name, name, log.length() > 2000 ? log.substring(0, 2000) : log);
            glDeleteShader(s);
            return 0;
        }
        return s;
    }

    // ---- GL state (Minecraft's state tracker must find everything as it left it)
    private int[] saveState() {
        int[] s = new int[16];
        s[0] = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING); s[1] = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        s[2] = glGetInteger(GL_CURRENT_PROGRAM); s[3] = glGetInteger(GL_VERTEX_ARRAY_BINDING); s[4] = glGetInteger(GL_ACTIVE_TEXTURE);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer v = stack.mallocInt(4); glGetIntegerv(GL_VIEWPORT, v); s[5] = v.get(0); s[6] = v.get(1); s[7] = v.get(2); s[8] = v.get(3);
        }
        s[9] = glIsEnabled(GL_DEPTH_TEST) ? 1 : 0; s[10] = glIsEnabled(GL_BLEND) ? 1 : 0; s[11] = glIsEnabled(GL_CULL_FACE) ? 1 : 0;
        s[12] = glIsEnabled(GL_SCISSOR_TEST) ? 1 : 0; s[13] = glGetBoolean(GL_DEPTH_WRITEMASK) ? 1 : 0;
        glActiveTexture(GL_TEXTURE0); s[14] = glGetInteger(GL_TEXTURE_BINDING_2D);
        s[15] = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        return s;
    }

    private void restoreState(int[] s) {
        for (int unit = 15; unit >= 1; --unit) { glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(GL_TEXTURE_2D, 0); }
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, s[14]);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, s[0]); glBindFramebuffer(GL_READ_FRAMEBUFFER, s[1]);
        glUseProgram(s[2]); glBindVertexArray(s[3]); glActiveTexture(s[4]);
        glViewport(s[5], s[6], s[7], s[8]);
        if (s[9] == 1) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
        if (s[10] == 1) glEnable(GL_BLEND); else glDisable(GL_BLEND);
        if (s[11] == 1) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
        if (s[12] == 1) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
        glDepthMask(s[13] == 1);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, s[15]);
        com.mojang.blaze3d.systems.RenderSystem.activeTexture(GL_TEXTURE0);
    }

    private void destroyBuffers() {
        for (int b = 0; b < 16; ++b) for (int k = 0; k < 2; ++k) if (textures[b][k] != 0) { glDeleteTextures(textures[b][k]); textures[b][k] = 0; }
        if (finalTexture != 0) { glDeleteTextures(finalTexture); finalTexture = 0; }
        if (blendTexture != 0) { glDeleteTextures(blendTexture); blendTexture = 0; }
        width = height = 0;
    }

    private void destroy() {
        destroyBuffers();
        for (Program p : programs) glDeleteProgram(p.id);
        if (capture != 0) glDeleteProgram(capture);
        if (copy != 0) glDeleteProgram(copy);
        if (blend != 0) glDeleteProgram(blend);
        glDeleteFramebuffers(fbo); glDeleteVertexArrays(vao); glDeleteBuffers(depthPbo);
        if (noise != 0) glDeleteTextures(noise);
        for (int t : custom.values()) glDeleteTextures(t);
    }
}
