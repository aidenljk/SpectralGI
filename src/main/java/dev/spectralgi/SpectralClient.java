package dev.spectralgi;

import java.nio.ByteBuffer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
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
    private static SpriteAtlasTexture blockAtlas;
    private static int atlasWidth, atlasHeight;
    private static boolean atlasDirty;
    private static final Presenter presenter = new Presenter();
    private static final CameraFrame cameraFrame = new CameraFrame();
    private static final Resolution resolution = new Resolution();
    private static final float scale = Settings.number("scale", .80f, .2f, 1);
    private static final int maxWidth = Settings.integer("maxWidth", 1280, 160, 7680);
    private static int flags = Settings.integer("flags", 7, 0, 7);
    private static final int bounces = Settings.integer("bounces", 5, 2, 12);
    private static final int photons = Settings.integer("photonGrid", 320, 16, 1024);
    private static final boolean denoise = Boolean.parseBoolean(System.getProperty("spectralgi.denoise", "true"));
    private static boolean initialized, enabled = true, failed, toggleDown, presented, logged;
    private static boolean fillingTranslucency;
    private static int width, height;
    private static double lastGpu;
    private static final Benchmark qa = Boolean.getBoolean("spectralgi.qa") ? new Benchmark() : null;

    public static void atlasReady(SpriteAtlasTexture atlas, SpriteLoader.StitchResult layout) {
        materials = new Materials(layout);
        blockAtlas = atlas;
        atlasWidth = layout.width(); atlasHeight = layout.height();
        atlasDirty = true;
    }

    public static boolean traced(ChunkBuilder.ChunkData data) {
        boolean resident=((SectionMesh.Owner)data).spectralgi$mesh().resident;
        return fillingTranslucency ? !resident : presented && resident;
    }

    public static void render(RenderTickCounter tick, Camera camera, Matrix4f view, Matrix4f projection,
                              Runnable rasterWaterAndGlass) {
        presented = false;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || blockAtlas == null) return;
        boolean f8 = GLFW.glfwGetKey(client.getWindow().getHandle(), GLFW.GLFW_KEY_F8) == GLFW.GLFW_PRESS;
        if (f8 && !toggleDown && client.currentScreen == null) {
            enabled = !enabled;
            if (client.player != null) client.player.sendMessage(Text.literal("Spectral GI " + (enabled ? "ON" : "OFF")), true);
        }
        toggleDown = f8;
        if (!enabled || failed) return;
        try {
            if (!initialized) {
                NativeBridge.load();
                initialized = true;
                presenter.initialize();
                LOG.info("OptiX JNI initialized | OpenGL {}", glGetString(GL_RENDERER));
            }
            if (atlasDirty) uploadAtlas();
            Scene.sync(camera.getBlockPos());
            if (Scene.count() == 0) return;
            int displayW = client.getFramebuffer().viewportWidth, displayH = client.getFramebuffer().viewportHeight;
            if (displayW < 1 || displayH < 1) return;
            width = resolution.width(Math.max(1, Math.min(maxWidth, Math.round(displayW * scale))), lastGpu);
            height = Math.max(1, Math.round((float)width * displayH / displayW));
            float dt = tick.getTickDelta(false);
            float[] lens = cameraFrame.read(camera, client.world, view, projection, dt);
            // Draw the vanilla base for resident water before blending the outer
            // tracing ring. Far translucent sections still draw at their normal stage.
            boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
            fillingTranslucency = true;
            try {
                glDepthMask(false);
                rasterWaterAndGlass.run();
            } finally {
                glDepthMask(depthMask);
                fillingTranslucency = false;
            }
            lastGpu = presenter.frame(width, height, lens, flags | (denoise ? 8 : 0), bounces, photons);
            presented = true;
            if (!logged) {
                LOG.info("First traced terrain frame | {}x{} -> {}x{} | {} | flags {} bounces {} photon grid {} OptiX HDR denoiser {}",
                        width, height, displayW, displayH, presenter.mode(), flags, bounces, photons, denoise);
                logged = true;
            }
        } catch (LinkageError | RuntimeException e) {
            failed = true;
            LOG.error("Spectral GI failed. Vanilla rendering remains available.", e);
            if (client.player != null) client.player.sendMessage(Text.literal("Spectral GI: " + e.getMessage()), false);
        }
    }

    private static void uploadAtlas() {
        int old = glGetInteger(GL_TEXTURE_BINDING_2D), pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int align = glGetInteger(GL_PACK_ALIGNMENT), row = glGetInteger(GL_PACK_ROW_LENGTH);
        int rows = glGetInteger(GL_PACK_SKIP_ROWS), pixels = glGetInteger(GL_PACK_SKIP_PIXELS);
        ByteBuffer rgba = MemoryUtil.memAlloc(Math.multiplyExact(Math.multiplyExact(atlasWidth, atlasHeight), 4));
        try {
            glBindTexture(GL_TEXTURE_2D, blockAtlas.getGlId());
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            glPixelStorei(GL_PACK_ALIGNMENT, 1); glPixelStorei(GL_PACK_ROW_LENGTH, 0);
            glPixelStorei(GL_PACK_SKIP_ROWS, 0); glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            NativeBridge.atlas(atlasWidth, atlasHeight, rgba);
            atlasDirty = false;
        } finally {
            MemoryUtil.memFree(rgba);
            glPixelStorei(GL_PACK_ALIGNMENT, align); glPixelStorei(GL_PACK_ROW_LENGTH, row);
            glPixelStorei(GL_PACK_SKIP_ROWS, rows); glPixelStorei(GL_PACK_SKIP_PIXELS, pixels);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
            glBindTexture(GL_TEXTURE_2D, old);
        }
    }

    public static void frameEnd() {
        if (qa != null) qa.frame(presented, failed, lastGpu, width, height, flags, bounces, photons, presenter.mode());
    }

    static void qaFlags(int mask) { flags=mask; }

    public static void close() {
        if (initialized) {
            try { presenter.close(); } finally { NativeBridge.close(); }
        }
        Scene.dispose();
        initialized = false;
    }
}
