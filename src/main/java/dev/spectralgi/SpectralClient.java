package dev.spectralgi;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.FogShape;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.render.chunk.ChunkBuilder;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.texture.SpriteLoader;
import net.minecraft.text.Text;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.lwjgl.opengl.GL33C.*;

public final class SpectralClient {
    static final Logger LOG = LoggerFactory.getLogger("SpectralGI");
    static volatile Materials materials;
    private static volatile PbrAtlas pbr;
    private static SpriteAtlasTexture blockAtlas;
    private static int atlasWidth, atlasHeight;
    private static boolean atlasDirty;
    private static final Presenter presenter = new Presenter();
    private static final FarField farField = new FarField();
    private static final CameraFrame cameraFrame = new CameraFrame();
    private static final Resolution resolution = new Resolution();
    private static final float scale = Settings.number("scale", .80f, .2f, 1);
    private static final int maxWidth = Settings.integer("maxWidth", 1280, 160, 7680);
    static int flags = Settings.integer("flags", 7, 0, 31);
    static int bounces = Settings.integer("bounces", 5, 2, 12);
    // 0 = no denoiser, 1 = OptiX HDR denoiser, 2 = DLSS Ray Reconstruction (falls back to OptiX).
    static int denoiser = Settings.integer("denoiser", Boolean.parseBoolean(System.getProperty("spectralgi.denoise", "true")) ? 2 : 0, 0, 2);
    // NVSDK_NGX_PerfQuality_Value: 0 performance, 1 balanced, 2 quality, 3 ultra performance, 5 DLAA;
    // -1 = automatic: the mode follows the GPU frame-time budget.
    static int dlssQuality = Settings.integer("dlssQuality", -1, -1, 5);
    private static final int[] AUTO_MODES = {2, 1, 0, 3};   // quality ... ultra performance
    private static final double[] UPSCALE = {1.5, 1.724, 2.0, 3.0};   // output / render size per auto mode
    private static final String[] AUTO_KEYS = {"spectralgi.dlss.quality", "spectralgi.dlss.balanced", "spectralgi.dlss.performance", "spectralgi.dlss.ultra_performance"};
    static final double budget = Settings.number("budgetMs", 15, 4, 50);
    private static FrameBudget autoBudget;
    private static int autoLevel, budgetW, budgetH, budgetDenoiser;
    private static Presets.Preset budgetPreset;
    static boolean neuralCache = Settings.flag("neuralCache", false);
    // ReSTIR DI for the lamps at the camera-visible surface (native flag 256; never in the reference mode)
    static boolean restir = Settings.flag("restir", true);
    // ReSTIR GI: light reaching the camera-visible surface from a second surface's diffuse lobe (native flag 512)
    static boolean restirGi = Settings.flag("restirGi", true);
    // vanilla's terrain fog over the traced image (-Dspectralgi.compositeFog=false: none)
    private static final boolean compositeFog = Settings.flag("compositeFog", true);
    private static final String DLSS_NONE = "DLSS not requested", DLSS_OFF = "DLSS off";
    static String dlssStatus = DLSS_NONE;
    private static int dlssW, dlssH, dlssQ = -1;
    private static int[] dlssSizes;   // optimal w, h, min w, h, max w, h
    private static boolean dlssOn, settingsDown;
    private static final boolean QA_SETTINGS = Boolean.getBoolean("spectralgi.qaSettings");
    private static int qaSettingsFrames;
    private static final boolean QA_OFFLINE = Boolean.getBoolean("spectralgi.qaOffline");
    private static final boolean QA_PHOTO = Boolean.getBoolean("spectralgi.qaPhoto");
    private static final boolean QA_QUEUE = Boolean.getBoolean("spectralgi.qaQueue");
    private static final boolean QA_CINEMA = Boolean.getBoolean("spectralgi.qaCinema");
    private static int qaCinemaFrames;
    private static int qaQueueFrames;
    private static int qaPhotoFrames;
    private static int qaOfflineFrames;

    /** QA: opens the offline settings, clicks options, scrolls the list, closes (saves) and logs each step. */
    private static void qaOffline(MinecraftClient client) {
        int f = ++qaOfflineFrames;
        if (f == 120) client.setScreen(new OfflineSettingsScreen(null, (RenderQueue.Job)null));
        if (!(client.currentScreen instanceof OfflineSettingsScreen screen)) return;
        java.util.List<net.minecraft.client.gui.widget.ButtonWidget> buttons = new java.util.ArrayList<>();
        for (var child : screen.children()) collect(child, buttons);
        if (f == 140 || f == 180) {
            LOG.info("QA offline: {} buttons, adaptive={} merging={} integrator={}, strict={}, samples={}", buttons.size(), screen.s.adaptive, screen.s.adaptiveMerging, screen.s.integrator, screen.s.strict, screen.s.samples);
            for (int i = 0; i < Math.min(8, buttons.size()); ++i) LOG.info("QA offline: button {} '{}' at {},{}", i, buttons.get(i).getMessage().getString(), buttons.get(i).getX(), buttons.get(i).getY());
        }
        if (f == 150 || f == 155 || f == 160) for (int i = 0; i < Math.min(3, buttons.size()); ++i) {
            var b = buttons.get(i);
            double x = b.getX() + b.getWidth() / 2.0, y = b.getY() + b.getHeight() / 2.0;
            boolean hit = screen.mouseClicked(x, y, 0);
            screen.mouseReleased(x, y, 0);
            LOG.info("QA offline: click {} -> handled={} label='{}'", i, hit, b.getMessage().getString());
        }
        if (f == 170) for (String key : new String[]{"spectralgi.offline.shader_pack", "spectralgi.offline.merge_alpha"}) {
            String prefix = Lang.get(key);
            for (var b : buttons) {
                if (!b.getMessage().getString().startsWith(prefix)) continue;
                StringBuilder seen = new StringBuilder(b.getMessage().getString());
                for (int i = 0; i < 7; ++i) {
                    b.onPress();
                    seen.append(" -> ").append(b.getMessage().getString());
                }
                LOG.info("QA offline: cycle {}", seen);
            }
        }
        if (f == 190) {
            boolean scrolled = screen.mouseScrolled(screen.width / 2.0, screen.height / 2.0, 0, -10);
            LOG.info("QA offline: scrolled={} first button now at y={}", scrolled, buttons.isEmpty() ? -1 : buttons.get(0).getY());
        }
        if (f == 230) {
            if (Boolean.getBoolean("spectralgi.qaOfflineClose")) screen.close(); else Settings.saveOfflineDefaults(screen.s);
            LOG.info("QA offline: saved defaults adaptive={} integrator={} strict={} samples={}", Settings.offlineDefaults().adaptive, Settings.offlineDefaults().integrator,
                    Settings.offlineDefaults().strict, Settings.offlineDefaults().samples);
        }
    }

    static void collect(net.minecraft.client.gui.Element e, java.util.List<net.minecraft.client.gui.widget.ButtonWidget> out) {
        if (e instanceof net.minecraft.client.gui.widget.ButtonWidget b) { out.add(b); return; }
        if (e instanceof net.minecraft.client.gui.ParentElement p) for (var c : p.children()) collect(c, out);
    }
    private static final int photons = Settings.integer("photonGrid", 320, 16, 1024);

    // Progressive unbiased accumulation while the camera is still (no denoiser, no filters).
    static boolean reference = Settings.flag("reference", false);
    static boolean spectralLive = Settings.flag("spectralLive", false);
    static int spectralSampling = Settings.integer("spectralSampling", 1, 0, 2);
    private static final boolean ASYNC_COMPILE = !Boolean.getBoolean("spectralgi.syncCompile");
    private static long compileStart, nextNotice;
    private static int compileFrames, continuedFrames;
    private static boolean initialized, enabled = true, failed, toggleDown, presented, logged;
    private static boolean fillingTranslucency;
    private static int width, height;
    private static double lastGpu, gpuEma;
    /** Smoothed GPU time per traced frame (QA statistics). */
    static double lastGpuMs() { return gpuEma; }
    private static final Benchmark qa = Boolean.getBoolean("spectralgi.qa") ? new Benchmark() : null;

    public static void atlasReady(SpriteAtlasTexture atlas, SpriteLoader.StitchResult layout) {
        finishRecording();
        forgetView();
        DetailAtlas.live = null;
        PbrAtlas next = null, old;
        try { next = new PbrAtlas(layout); } catch (RuntimeException e) { LOG.warn("PBR atlas could not be built", e); }
        materials = new Materials(layout, next);
        synchronized (SpectralClient.class) { old = pbr; pbr = next; }
        if (old != null) old.free();
        blockAtlas = atlas;
        atlasWidth = layout.width(); atlasHeight = layout.height();
        atlasDirty = true;
        // the animated sprites of this atlas and where they sit (spriteFrame)
        animatedSprites.clear();
        frozenFrames.clear();
        for (var sprite : layout.regions().values()) {
            try (var animation = sprite.createAnimation()) {
                if (animation != null) animatedSprites.put(sprite.getContents(), new int[]{sprite.getX(), sprite.getY()});
            } catch (RuntimeException e) { LOG.warn("Animated sprite {} could not be inspected", sprite.getContents().getId(), e); }
        }
    }

    // Animated sprites (lava, fire, kelp, sea lanterns, portals ...): as vanilla uploads a sprite's next frame into its
    // atlas texture, the same pixels go into the traced atlas, including its CPU snapshot source. Animated
    // blocks then move in the traced picture, and the traced cutout shapes are those vanilla rasterizes: the composite
    // is depth-tested against vanilla's terrain, where a kelp frond of another frame showed as dark texels.
    private static final java.util.IdentityHashMap<net.minecraft.client.texture.SpriteContents, int[]> animatedSprites = new java.util.IdentityHashMap<>();
    // While accumulating one static scene, keep only the last upload of each sprite.
    // The atlas used by snapshots stays in step with the one being traced.
    private static final java.util.IdentityHashMap<net.minecraft.client.texture.SpriteContents, ByteBuffer> frozenFrames = new java.util.IdentityHashMap<>();
    private static final boolean animate = Settings.flag("animatedTextures", true);

    /** SpriteMixin: `contents` uploads the frame at (skipX, skipY) of images[0] to (x, y) of its atlas (render thread). */
    public static void spriteFrame(net.minecraft.client.texture.SpriteContents contents, int x, int y, int skipX, int skipY,
                                   net.minecraft.client.texture.NativeImage[] images) {
        if (!animate || animatedSprites.isEmpty() || atlasDirty || tracedAtlasWidth == 0) return;
        int[] at = animatedSprites.get(contents);
        if (at == null || images == null || images.length == 0 || images[0] == null) return;
        if (!com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) return;
        var image = images[0];
        int w = contents.getWidth(), h = contents.getHeight();
        if (x != at[0] || y != at[1] || image.getFormat() != net.minecraft.client.texture.NativeImage.Format.RGBA || skipX < 0 || skipY < 0
                || skipX > image.getWidth() - w || skipY > image.getHeight() - h || x < 0 || y < 0
                || x > tracedAtlasWidth - w || y > tracedAtlasHeight - h) return;
        long pixels = ((dev.spectralgi.mixin.ImageAccess)(Object)image).spectralgi$pointer();
        if (pixels == 0) return;
        long row = 4L * w, stride = 4L * image.getWidth();
        long first = pixels + skipY * stride + 4L * skipX;
        // Vanilla may issue a newer frame between leaving reference and the next trace.
        boolean defer = reference || frozenFrames.containsKey(contents);
        try {
            if (!defer && image.getWidth() <= 32768 && (h - 1L) * stride + row <= Integer.MAX_VALUE) {
                // A view, valid only for this callback. The renderer copies out the frame
                // before returning, including the staging needed for asynchronous uploads.
                int span = (int)((h - 1L) * stride + row);
                applyFrame(x, y, w, h, image.getWidth(), MemoryUtil.memByteBuffer(first, span));
                return;
            }
            // Reference accumulation owns a packed copy of the last frame of each sprite.
            // Very wide sheets may also need packing to fit the direct buffer address range.
            int bytes = Math.toIntExact(row * h);
            ByteBuffer frame = defer ? frozenFrames.computeIfAbsent(contents, k -> ByteBuffer.allocateDirect(bytes))
                                     : ByteBuffer.allocateDirect(bytes);
            long staged = MemoryUtil.memAddress(frame);
            if (stride == row) MemoryUtil.memCopy(first, staged, bytes);
            else for (int r = 0; r < h; ++r) MemoryUtil.memCopy(first + r * stride, staged + r * row, row);
            if (!defer) applyFrame(x, y, w, h, w, frame);
        } finally {
            java.lang.ref.Reference.reachabilityFence(image);
        }
    }

    private static void resumeFrames() {
        for (var saved : frozenFrames.entrySet()) {
            var sprite = saved.getKey();
            int[] at = animatedSprites.get(sprite);
            if (at != null) applyFrame(at[0], at[1], sprite.getWidth(), sprite.getHeight(), sprite.getWidth(), saved.getValue());
        }
        frozenFrames.clear();
    }

    private static void applyFrame(int x, int y, int w, int h, int stride, ByteBuffer frame) {
        if (!initialized || failed) return;
        try {
            NativeBridge.atlasFrame(x, y, w, h, stride, frame);
        } catch (RuntimeException | LinkageError e) {
            animatedSprites.clear();
            LOG.warn("Animated textures are off: the renderer did not take a sprite frame", e);
        }
    }

    public static boolean traced(ChunkBuilder.ChunkData data) {
        boolean resident=((SectionMesh.Owner)data).spectralgi$mesh().resident;
        return fillingTranslucency ? !resident : presented && resident;
    }

    /** View and projection of the current frame (shader pack uniforms, ShaderPost). */
    static final Matrix4f lastView = new Matrix4f(), lastProjection = new Matrix4f();

    /** The background behind a reconstructed cutout must not contain the same rasterized leaf. */
    public static void beforeTerrain(Camera camera) {
        farField.beginOpaque(customSky() && !reference && !Scene.coversRenderDistance() &&
                camera.getSubmersionType() == CameraSubmersionType.NONE);
        farField.captureSky(tracing() && !customSky() && denoiser > 0 && compositeFog && !reference && Scene.coversRenderDistance()
                && camera.getSubmersionType() == CameraSubmersionType.NONE);
    }

    private static int transportFlags(int base, GraphicsProgram program) {
        LiveTransport budget = Film.ENABLED && Film.sampling != null ? Film.sampling :
                LiveTransport.selected(spectralLive || program.requiresSpectralWalk(), spectralSampling);
        return budget.flags(base, program);
    }

    // A cold driver cache can take seconds even for the compact camera.
    // Keep the normal terrain, entities, sky and translucency until both
    // the primary pass and the requested transport program are available.
    private static boolean programsReady(MinecraftClient client, int transport) {
        if (!ASYNC_COMPILE) return true;
        boolean ready = NativeBridge.prepareLive(transport, GraphicsBridge.program(), Film.ENABLED);
        if (ready && compileStart == 0) return true;
        long now = System.nanoTime();
        if (ready) {
            LOG.info("Live programs ready after {} raster frames and {} traced frames ({} ms)",
                    compileFrames - continuedFrames, continuedFrames, (now - compileStart) / 1_000_000);
            compileStart = 0;
            return true;
        }
        if (compileStart == 0) {
            compileStart = now;
            compileFrames = continuedFrames = 0;
            nextNotice = now + 800_000_000L;
        }
        ++compileFrames;
        if (now >= nextNotice && client.player != null && client.currentScreen == null) {
            client.player.sendMessage(Lang.text("spectralgi.compiling"), true);
            nextNotice = now + 3_000_000_000L;
        }
        return false;
    }

    public static void render(RenderTickCounter tick, Camera camera, Matrix4f view, Matrix4f projection,
                              Runnable rasterWaterAndGlass) {
        farField.endOpaque();
        boolean wasReady = presented;
        presented = false;
        LiveEntities.begin();
        lastView.set(view); lastProjection.set(projection);
        if (RenderQueue.postHook == null) RenderQueue.postHook = OfflineShader::select;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || blockAtlas == null) return;
        boolean f8 = GLFW.glfwGetKey(client.getWindow().getHandle(), GLFW.GLFW_KEY_F8) == GLFW.GLFW_PRESS;
        if (f8 && !toggleDown && client.currentScreen == null) {
            enabled = !enabled;
            // switching on again after a failure is a retry (a transient error, e.g. GPU memory, need not cost a restart)
            if (enabled && failed) { failed = false; logged = false; LOG.info("Spectral GI: retrying after the last failure"); }
            if (client.player != null) client.player.sendMessage(Lang.text(enabled ? "spectralgi.toggle.on" : "spectralgi.toggle.off"), true);
        }
        toggleDown = f8;
        boolean f9 = GLFW.glfwGetKey(client.getWindow().getHandle(), GLFW.GLFW_KEY_F9) == GLFW.GLFW_PRESS;
        if (f9 && !photoDown && client.currentScreen == null && wasReady && lastPresented != null) PhotoMode.capture(client);
        photoDown = f9;
        boolean f10 = GLFW.glfwGetKey(client.getWindow().getHandle(), GLFW.GLFW_KEY_F10) == GLFW.GLFW_PRESS;
        if (f10 && !recordDown && client.currentScreen == null && (wasReady || Cinema.recording()) && lastPresented != null) CinemaScreen.toggleRecording(client);
        recordDown = f10;
        // While the render queue works in game, the GPU belongs to it: vanilla draws the world meanwhile.
        if (RenderQueue.running()) return;
        boolean f7 = GLFW.glfwGetKey(client.getWindow().getHandle(), GLFW.GLFW_KEY_F7) == GLFW.GLFW_PRESS;
        if (f7 && !settingsDown && client.currentScreen == null) client.setScreen(new SettingsScreen(null));
        settingsDown = f7;
        // QA only: show the settings screen once so captures can verify it.
        if (QA_SETTINGS && client.currentScreen == null && ++qaSettingsFrames == 150) client.setScreen(new SettingsScreen(null));
        if (QA_OFFLINE) qaOffline(client);
        if (QA_PHOTO && wasReady && client.currentScreen == null && ++qaPhotoFrames == 200) PhotoMode.capture(client);
        if (EntityQa.ENABLED && wasReady && lastPresented != null) EntityQa.frame(client);
        if (QA_CINEMA && wasReady) {
            // QA: record ~1.5 s, then queue a small cinema job (rendered later, e.g. from the title screen)
            int f = ++qaCinemaFrames;
            if (f == 60 || f == 150) CinemaScreen.toggleRecording(client);
            if (f == 152) {
                java.nio.file.Path rec = CinemaScreen.latestRecording();
                if (rec != null) {
                    RenderQueue.Job job = new RenderQueue.Job();
                    job.id = "qa-cinema-" + rec.getFileName(); job.type = "cinema"; job.scene = rec;
                    job.settings = Settings.offlineDefaults();
                    job.settings.width = 320; job.settings.height = 200; job.settings.samples = 16; job.settings.fps = 12;
                    job.settings.denoiser = OfflineSettings.Denoiser.OPTIX_TEMPORAL;
                    RenderQueue.add(job);
                    LOG.info("QA cinema: queued {} from {}", job.id, rec);
                }
            }
        }
        if (QA_QUEUE) {
            // QA: render queue list, then the first job's screen (screenshot at the end of the run)
            int f = ++qaQueueFrames;
            if (f == 120) client.setScreen(new RenderQueueScreen(null));
            if (f == 170 && client.currentScreen instanceof RenderQueueScreen q && Boolean.getBoolean("spectralgi.qaQueueOpen"))
                q.mouseClicked(q.width / 2.0, 32 + 13, 0);
        }
        if (!enabled || failed) { compileStart = 0; return; }
        if (!TerrainProvider.VANILLA && (!TerrainProvider.COMPACT || !SodiumCapture.available())) return;
        try {
            if (!initialized) {
                NativeBridge.load();
                initialized = true;
                presenter.initialize();
                LOG.info("OptiX JNI initialized | OpenGL {}", glGetString(GL_RENDERER));
                loadHdri();
                if (Presets.preset != Presets.Preset.CUSTOM) Presets.apply(Presets.preset);
            }
            if (atlasDirty) uploadAtlas();
            if (!reference && !frozenFrames.isEmpty()) resumeFrames();
            SunTexture.ensure(client);
            Scene.setRenderDistance(client.options.getClampedViewDistance());
            Scene.sync(camera,client.getFramebuffer().viewportHeight,projection);
            Scene.fillSecondary(client, camera.getBlockPos());
            Scene.syncHorizon(client.world, camera.getBlockPos());
            // The director releases its sampling override at the end of
            // each take. Linking the user's default walk in that gap can
            // block the next script (even quit) on an unused program.
            if (Film.betweenTakes()) { compileStart = 0; return; }
            // A high flight can leave every terrain section below the capture radius.
            // Atmosphere still owns the sky, and empty OptiX traversals are well-defined misses.
            if (Scene.count() == 0 && !(WeatherState.sky && client.world.getDimension().hasSkyLight())) return;
            int displayW = client.getFramebuffer().viewportWidth, displayH = client.getFramebuffer().viewportHeight;
            if (displayW < 1 || displayH < 1) return;
            prepareBudget(displayW, displayH);
            // Don't move a DLSS ladder based on OptiX fallback costs. Resolution owns that budget.
            // A raster-only draw during linking has no new GPU timing.
            // Never count a stalled trace repeatedly while the game keeps drawing.
            double previousGpu = wasReady ? lastGpu : 0;
            if (dlssOn && wasReady && !reference && denoiser == 2) Presets.frame(client, camera, previousGpu, budget);
            int outW, outH;
            if (useDlss(displayW, displayH, previousGpu)) {
                width = dlssSizes[0]; height = dlssSizes[1]; outW = displayW; outH = displayH;
            } else {
                int limit = Math.max(1, Math.min(maxWidth, Math.round(displayW * scale)));
                width = resolution.width(limit, previousGpu, reference);
                height = Math.max(1, Math.round((float)width * displayH / displayW));
                outW = width; outH = height;
            }
            float dt = tick.getTickDelta(false);
            float[] lens = cameraFrame.read(camera, client.world, view, projection, dt);
            if (lens == null) return;
            int transport = flags | (reference ? 32 : denoiser > 0 ? 8 : 0);
            if (!reference) transport |= (neuralCache ? 128 : 0) | (restir ? 256 : 0) | (restirGi ? 512 : 0);
            int base = transport;
            transport = transportFlags(base, GraphicsBridge.program());
            boolean ready = programsReady(client, transport);
            if (!ready) {
                // During a file change we can still trace the current view
                // with the last installed file. Film holds the shot clock
                // while compiling. Reference never mixes two programs.
                var previous = reference ? null : GraphicsBridge.packs.previous();
                if (previous == null) return;
                transport = transportFlags(base, previous);
                if (!NativeBridge.prepareLive(transport, previous)) return;
                lens = GraphicsBridge.packs.continueWithPrevious(lens);
            }
            LiveEntities.frame();
            boolean fogged = compositeFog && camera.getSubmersionType() == CameraSubmersionType.NONE;
            float daylight = !reference && CameraFrame.lightLook && camera.getSubmersionType() == CameraSubmersionType.NONE
                    ? lens[17] : 0;
            float aerial = fogged && lens[31] == 0 ? CameraFrame.aerialStrength * daylight : 0;
            // Reconstruct the fade with the surface it belongs to, not the nearest depth in a jittered footprint.
            boolean nativeFog = denoiser > 0 && !reference;
            var fade = fogged ? LiveDisplay.Fog.fromGame(RenderSystem.getShaderFogStart(),
                    RenderSystem.getShaderFogEnd(), RenderSystem.getShaderFogShape() == FogShape.SPHERE,
                    RenderSystem.getShaderFogColor(), aerial) : LiveDisplay.Fog.CLEAR;
            var display = CameraFrame.display(daylight, fade);
            NativeBridge.look(display.bloom(), display.night());
            if (nativeFog) fade.apply();
            lastGpu = presenter.prepare(width, height, outW, outH, lens, transport, bounces, photons);
            // One-tick events may have their own meter. Save the exposure
            // of this image with the lens used to trace it.
            var image = new SceneSnapshot.PresentedView(lens, cameraFrame.originX(), cameraFrame.originZ(),
                    NativeBridge.exposure(), NativeBridge.frameMedium(false), CameraFrame.liveTiers(), display);
            daylight = image.display().daylight();
            fade = image.display().fog();
            fogged = fade.end() > fade.start();
            if (Cinema.recording()) {
                try { Cinema.recordFrame(image.lens(), image.originX(), image.originZ(), image.exposure()); }
                catch (java.io.IOException failure) { CinemaScreen.reportFailure(client,failure); }
            }
            if (lastGpu > 0 && lastGpu < 500) gpuEma = gpuEma <= 0 ? lastGpu : gpuEma * .95 + lastGpu * .05;
            // Far field: vanilla's opaque terrain beyond the traced sections, re-lit with a model fitted to the trace
            // (before vanilla's water / glass of those sections is blended over it).
            if (PromoQa.ENABLED) PromoQa.depth(client, presenter, projection);
            if (!reference) farField.apply(client, camera, view, projection, lens, presenter.tracedTexture(), presenter.tracedDepth(),
                    presenter.skyPlate(), presenter.cloudVolume(), presenter.glowPlate(),
                    fade.aerial(), nativeFog && fogged, daylight, image.exposure());
            // Vanilla draws just resident sections beneath the composite. Sodium owns one
            // batched translucent pass, so draw it all here and skip the later duplicate.
            boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
            fillingTranslucency = true;
            try {
                glDepthMask(false);
                rasterWaterAndGlass.run();
            } finally {
                glDepthMask(depthMask);
                fillingTranslucency = false;
            }
            // Vanilla's terrain fog over the traced pixels (not under water / lava: the trace has the real medium there).
            Presenter.Fog fog = null;
            if (fogged && !nativeFog)
                fog = new Presenter.Fog(fade, new Matrix4f(projection).mul(view).invert(), lens);
            presenter.composite(client, camera, projection, view, fog, daylight);
            if (ready) GraphicsBridge.packs.presented();
            else ++continuedFrames;
            lastPresented = image;
            presented = true;
            if (Film.ENABLED) Film.transport = transport;
            if (dlssOn && !NativeBridge.dlssActive()) {
                // DLSS failed inside the renderer: stay on the OptiX path (no retry every frame).
                dlssOn = false;
                dlssStatus = NativeBridge.dlssStatus();
                denoiser = 1;
                LOG.warn("{}", dlssStatus);
            }
            if (!logged) {
                LOG.info("First traced terrain frame | {}x{} -> {}x{} | {} | flags {} bounces {} photon grid {} denoiser: {}",
                        width, height, displayW, displayH, presenter.mode(), transport, bounces, photons, dlssStatus);
                logged = true;
            }
        } catch (LinkageError | RuntimeException e) {
            compileStart = 0;
            failed = true;
            LOG.error("Spectral GI failed. Vanilla rendering remains available.", e);
            if (client.player != null) client.player.sendMessage(Lang.text("spectralgi.error", String.valueOf(e.getMessage())), false);
        }
    }

    // Publish the camera, medium, exposure and controls together, after a successful composite.
    static volatile SceneSnapshot.PresentedView lastPresented;

    /** The next frame cannot capture or suppress terrain from an obsolete world or atlas. */
    static void forgetView() {
        presented = false;
        lastPresented = null;
        lastGpu = gpuEma = 0;
        budgetW = 0;
        compileStart = 0;
    }

    static float[] lastLens() {
        var view = lastPresented;
        return view == null ? null : view.lens();
    }
    static float lastExposure() {
        var view = lastPresented;
        return view == null ? 0 : view.exposure();
    }

    static boolean materialMaps;
    static int tracedAtlasWidth, tracedAtlasHeight;
    private static boolean photoDown, recordDown;

    /** Tracing on / off (F8 does the same; the promo capture uses it for the vanilla "RTX OFF" frames). */
    static void setEnabled(boolean on) { enabled = on; }
    public static void openRenderQueue(Screen parent) { MinecraftClient.getInstance().setScreen(new RenderQueueScreen(parent)); }

    /** Sky tilt (radians) for vanilla's sky pass: the traced sun's path while tracing (sky is drawn before terrain, so
     *  this is the previous frame's state), vanilla's otherwise. */
    public static float skyTilt() {
        MinecraftClient client = MinecraftClient.getInstance();
        return tracing() ? CameraFrame.skyTiltRadians(client.world) : 0;
    }

    /** The primary rays supplied their own sky for this frame. */
    public static boolean customSky() {
        var lens = lastLens();
        return tracing() && lens != null && lens.length > 32 && ((int)lens[32] & 1) != 0;
    }

    /** Replace only an event that our local surface solver accepted. */
    public static boolean waterEntry(net.minecraft.entity.Entity body) {
        var lens=lastLens();
        return tracing() && !reference && dev.spectralgi.api.Environment.entrySpray(lens) &&
                cameraFrame.waterEntry(body);
    }

    public static boolean customPrecipitation() {
        var lens = lastLens();
        return tracing() && lens != null && lens.length > 35 && ((int)lens[32] & 16) != 0;
    }

    /** Whether the world is currently being path traced (last frame was presented). */
    public static boolean tracing() { return enabled && initialized && !failed && presented; }

    /** Build off-screen sections during setup and OptiX linking. Suppression of vanilla
     * draws still requires a complete frame, including for Sodium. */
    static boolean capturingTerrain() {
        return enabled && initialized && !failed && !RenderQueue.running() &&
                (presented || compileStart != 0 || Film.betweenTakes());
    }

    /** Status shown in the settings screen: the active reconstruction and, in Auto, the chosen mode. */
    static String statusLine() {
        // (the renderer's own DLSS status line - sizes, model, failure reasons - stays as it reports it)
        String dlss = dlssStatus.equals(DLSS_NONE) ? Lang.get("spectralgi.status.dlss_none") : dlssStatus.equals(DLSS_OFF) ? Lang.get("spectralgi.status.dlss_off") : dlssStatus;
        String preset = dlssOn ? Presets.status(true) : "";
        if (!preset.isEmpty()) return Lang.get("spectralgi.status.adaptive", dlss, preset);
        if (!dlssOn || dlssQuality >= 0) return dlss;
        return Lang.get("spectralgi.status.auto", dlss, Lang.get(AUTO_KEYS[autoLevel]));
    }

    private static void prepareBudget(int displayW, int displayH) {
        // A taller window can double the work without changing the capped ray width.
        // Reset both the timing window and the learned costs, not on individual rung changes.
        int mode = reference ? -1 : denoiser;
        boolean auto = mode == 2 && dlssQuality < 0;
        if (displayW == budgetW && displayH == budgetH && mode == budgetDenoiser &&
                budgetPreset == Presets.preset && auto == (autoBudget != null)) return;
        budgetW = displayW; budgetH = displayH;
        budgetDenoiser = mode;
        budgetPreset = Presets.preset;
        lastGpu = gpuEma = 0;
        resolution.reset();
        long now = System.nanoTime();
        if (budgetPreset == Presets.Preset.ADAPTIVE) Presets.resetBudget(now);
        autoLevel = 2;
        autoBudget = auto ? new FrameBudget(AUTO_MODES.length) : null;
        if (auto) autoBudget.reset(now, true);
    }

    private static boolean useDlss(int displayW, int displayH, double previousGpu) {
        boolean wanted = denoiser == 2 && !reference && presenter.interop();
        if (!wanted) {
            if (dlssOn) { NativeBridge.dlss(0, 0, 0); dlssOn = false; dlssStatus = DLSS_OFF; }
            dlssQ = -1;
            return false;
        }
        int mode = dlssQuality >= 0 ? dlssQuality : autoMode(previousGpu);
        if (displayW != dlssW || displayH != dlssH || mode != dlssQ) {
            dlssW = displayW; dlssH = displayH; dlssQ = mode;
            dlssSizes = NativeBridge.dlss(displayW, displayH, mode);
            dlssOn = dlssSizes != null;
            dlssStatus = NativeBridge.dlssStatus();
            LOG.info("{}", dlssStatus);
        }
        return dlssOn;
    }

    /** DLSS Auto has no bounce steps. Every change costs a history reset. */
    private static int autoMode(double previousGpu) {
        if (!dlssOn) return AUTO_MODES[autoLevel];
        long now = System.nanoTime();
        double ratio = autoLevel > 0 ? UPSCALE[autoLevel] / UPSCALE[autoLevel - 1] : 1;
        int next = autoBudget.choose(0, autoLevel, previousGpu, budget, ratio * ratio, true, true, now);
        if (next != autoLevel) {
            autoLevel = next;
            autoBudget.reset(now, true);
        }
        return AUTO_MODES[autoLevel];
    }

    /** -Dspectralgi.hdri=path.hdr replaces the procedural daytime sky (relative to the game directory). */
    private static void loadHdri() {
        String path = System.getProperty("spectralgi.hdri", "").trim();
        if (path.isEmpty()) return;
        Path file = Path.of(path).toAbsolutePath();
        try {
            NativeBridge.hdri(file.toString());
            LOG.info("HDRI environment loaded from {}", file);
        } catch (RuntimeException e) {
            LOG.warn("HDRI {} could not be loaded; using the procedural sky", file, e);
        }
    }

    private static void uploadAtlas() {
        int old = glGetInteger(GL_TEXTURE_BINDING_2D), pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int align = glGetInteger(GL_PACK_ALIGNMENT), row = glGetInteger(GL_PACK_ROW_LENGTH);
        int rows = glGetInteger(GL_PACK_SKIP_ROWS), pixels = glGetInteger(GL_PACK_SKIP_PIXELS);
        // Native staging copies and material generation consume this synchronously.
        // Release it before publishing the material slabs, even if a pack fails.
        ByteBuffer rgba = MemoryUtil.memAlloc(EntityAtlas.blockRgbaBytes(atlasWidth, atlasHeight));
        try {
            glBindTexture(GL_TEXTURE_2D, blockAtlas.getGlId());
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            glPixelStorei(GL_PACK_ALIGNMENT, 1); glPixelStorei(GL_PACK_ROW_LENGTH, 0);
            glPixelStorei(GL_PACK_SKIP_ROWS, 0); glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            PbrAtlas p;
            synchronized (SpectralClient.class) { p = pbr; }
            DetailAtlas pool = p != null && p.width() == atlasWidth && p.height() == atlasHeight ? p.detail : null;
            DetailAtlas.live = null;
            int reserve = LiveEntities.reserved(atlasWidth, atlasHeight) + (pool == null ? 0 : pool.rows());
            NativeBridge.atlasReserved(atlasWidth, atlasHeight, reserve, rgba);
            LiveEntities.atlasReset();
            synchronized (SpectralClient.class) {
                tracedAtlasWidth = atlasWidth; tracedAtlasHeight = atlasHeight;
                materialMaps = false;
            }
            synchronized (SpectralClient.class) { if (p == pbr) pbr = null; }
            if (p != null) try {
                if (p.width() == atlasWidth && p.height() == atlasHeight) {
                    p.generate(rgba);
                    MemoryUtil.memFree(rgba);
                    rgba = null;
                    p.upload();
                    DetailAtlas.live = pool;
                    synchronized (SpectralClient.class) { materialMaps = true; }
                    LOG.info("PBR atlas: {} sprites with resource-pack _s/_n, {} generated from the material database",
                             PbrAtlas.packSprites, PbrAtlas.generatedSprites);
                }
            } catch (UnsatisfiedLinkError e) {
                LOG.warn("Native renderer has no PBR atlas entry point; using flat materials");
            } finally { p.free(); }
            atlasDirty = false;
        } finally {
            if (rgba != null) MemoryUtil.memFree(rgba);
            glPixelStorei(GL_PACK_ALIGNMENT, align); glPixelStorei(GL_PACK_ROW_LENGTH, row);
            glPixelStorei(GL_PACK_SKIP_ROWS, rows); glPixelStorei(GL_PACK_SKIP_PIXELS, pixels);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
            glBindTexture(GL_TEXTURE_2D, old);
        }
    }

    public static void frameEnd() {
        // every frame, title screen included (its render queue renders photos there too)
        if (RenderQueue.postHook == null) RenderQueue.postHook = OfflineShader::select;
        // promo capture at the END of the frame: mid-frame (in render) the framebuffer had only the opaque terrain -
        // no water, no glass, no traced composite
        if (PromoQa.ENABLED) PromoQa.frame(MinecraftClient.getInstance(), presenter, compileStart != 0);
        if (Film.ENABLED) Film.frame(MinecraftClient.getInstance(), compileStart != 0, presented, failed);
        if (qa != null) qa.frame(presented, failed, lastGpu, width, height, flags, bounces, photons, presenter.mode());
    }

    static void qaFlags(int mask) { flags=mask; }

    /** GPU time of the last traced frame (not smoothed) and its internal size, for capture statistics. */
    static double lastFrameGpuMs() { return lastGpu; }
    static int renderWidth() { return width; }
    static int renderHeight() { return height; }

    /** Superseded by traced geometry, or the off-camera film operator. */
    public static boolean entityTraced(net.minecraft.entity.Entity entity) {
        if (Film.observer(entity)) return true;
        if (entity instanceof net.minecraft.entity.LightningEntity) {
            var view = lastPresented;
            if (view == null) return false;
            float[] c = view.lens();
            return tracing() && c.length>61 && c[61]>0 &&
                    entity.squaredDistanceTo(view.originX()+c[57],c[58],view.originZ()+c[59])<.01;
        }
        return tracing() && LiveEntities.traced(entity);
    }

    /** Only a completed primary model in the presented frame replaces the world draw. */
    public static boolean blockEntityTraced(net.minecraft.block.entity.BlockEntity block) {
        return tracing() && LiveEntities.replaces(block);
    }

    /** Film director (Film): this frame's camera {x, y, z, yaw, pitch} or null, and its field of view or 0. */
    public static double[] filmCamera(float tickDelta) { return Film.camera(tickDelta); }
    public static float filmFov() { return Film.fov(); }

    /** A take owns a single terrain world and block atlas. End it
     * before replacing either so later meshes never use obsolete UVs. */
    public static void finishRecording() {
        if (Cinema.recording()) CinemaScreen.toggleRecording(MinecraftClient.getInstance());
    }

    public static void close() {
        if (Film.ENABLED) Film.stop();
        ShaderPost.reload();
        if (Cinema.recording()) {
            try { Cinema.stopRecording(); }
            catch (java.io.IOException | RuntimeException e) { LOG.warn("Finishing recording on exit", e); }
        }
        if (initialized) {
            try { farField.close(); presenter.close(); } finally { NativeBridge.close(); }
        }
        Scene.dispose();
        DetailAtlas.live = null;
        synchronized (SpectralClient.class) {
            tracedAtlasWidth = tracedAtlasHeight = 0;
            materialMaps = false;
            if (pbr != null) { pbr.free(); pbr = null; }
        }
        animatedSprites.clear();
        frozenFrames.clear();
        initialized = false;
        forgetView();
        GraphicsBridge.packs.reset();
    }
}
