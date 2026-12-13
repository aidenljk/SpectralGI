package dev.spectralgi;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** JNI entry points. All OpenGL interop calls belong on the thread owning the GL context. */
public final class NativeBridge {
    private static final String RESOURCE = "/native/windows-x86_64/";
    private static boolean libraryLoaded;
    private NativeBridge() {}

    /**
     * Offline rendering without a world (title screen queue): the native library and the programs the offline
     * instance compiles, without creating the real-time renderer (load() does that when a world starts).
     */
    public static synchronized void loadOffline() {
        try {
            loadLibrary();
            offlineSetup(resource("pathtrace.optixir"), resource("offline.ptx"));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not load the SpectralGI native renderer", e);
        }
    }

    private static native void offlineSetup(byte[] pipelinePtx, byte[] offlinePtx);

    public static synchronized void load() {
        try {
            loadLibrary();
            init(resource("pathtrace.optixir"));
            try {
                nrcModule(resource("nrc.ptx"));
            } catch (RuntimeException | IOException e) {
                SpectralClient.LOG.warn("Neural radiance cache unavailable", e);
            }
            try {
                offlinePtx(resource("offline.ptx"));
            } catch (RuntimeException | IOException e) {
                SpectralClient.LOG.warn("Offline programs unavailable", e);
            }
            try {
                postModule(resource("post.ptx"));
            } catch (RuntimeException | IOException e) {
                SpectralClient.LOG.warn("Display kernels unavailable, using the OptiX fallback", e);
            }
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not load the SpectralGI native renderer", e);
        }
    }

    /** Extracts (content-checked) and loads the native library and its companions, once per process. */
    private static void loadLibrary() throws IOException, NoSuchAlgorithmException {
        if (libraryLoaded) return;
        // Linux (headless offline rendering on rented GPUs): libspectralgi.so and its companions (libngxbridge.so,
        // the DLSS feature library) from a folder; the device code (PTX) still comes from the jar.
        String nativeDir = System.getProperty("spectralgi.nativeDir");
        if (nativeDir != null && !nativeDir.isEmpty()) {
            System.load(Path.of(nativeDir, "libspectralgi.so").toAbsolutePath().toString());
            libraryLoaded = true;
            return;
        }
        byte[] library = resource("spectralgi.dll");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(library);
        Path cache = Path.of(".spectralgi", "native", HexFormat.of().formatHex(digest)).toAbsolutePath();
        Files.createDirectories(cache);
        Path dll = cache.resolve("spectralgi.dll");
        if (!Files.isRegularFile(dll) || !MessageDigest.isEqual(digest,
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dll)))) {
            Path stage = Files.createTempFile(cache, "staging-", ".dll");
            try {
                Files.write(stage, library);
                Files.move(stage, dll, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(stage);
            }
        }
        // DLSS Ray Reconstruction: MSVC bridge + NVIDIA feature library next to the renderer DLL.
        for (String extra : new String[]{"ngxbridge.dll", "nvngx_dlssd.dll", "tbb12.dll", "OpenImageDenoise_core.dll",
                                 "OpenImageDenoise_device_cpu.dll", "OpenImageDenoise_device_cuda.dll", "OpenImageDenoise.dll", "embree4.dll"}) {
            try (InputStream in = NativeBridge.class.getResourceAsStream(RESOURCE + extra)) {
                if (in == null) continue;
                Path target = cache.resolve(extra);
                byte[] bytes = in.readAllBytes();
                // Compare contents, not sizes: rebuilt DLLs can have exactly the same length.
                if (!Files.isRegularFile(target) || !MessageDigest.isEqual(
                        MessageDigest.getInstance("SHA-256").digest(bytes),
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target)))) {
                    Path stage = Files.createTempFile(cache, "staging-", ".dll");
                    try {
                        Files.write(stage, bytes);
                        Files.move(stage, target, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(stage);
                    }
                }
            }
        }
        System.load(dll.toString());
        libraryLoaded = true;
        prune(cache);
    }

    /**
     * Removes the extracted natives of other builds next to this one (each build's files live in a folder named by
     * the SHA-256 of its renderer DLL: ~135 MB per build, and nothing ever removed them). Background, best effort:
     * a folder another running game holds open keeps its locked DLLs and is tried again next time.
     */
    private static void prune(Path current) {
        Thread t = new Thread(() -> {
            Path root = current.getParent();
            try (var list = Files.list(root)) {
                for (Path dir : (Iterable<Path>) list::iterator) {
                    String name = dir.getFileName().toString();
                    if (dir.equals(current) || !Files.isDirectory(dir) || !name.matches("[0-9a-f]{64}")) continue;
                    boolean empty = true;
                    try (var files = Files.list(dir)) {
                        for (Path f : (Iterable<Path>) files::iterator) {
                            try { if (Files.isRegularFile(f)) Files.delete(f); else empty = false; } catch (IOException e) { empty = false; }
                        }
                    }
                    if (empty) Files.deleteIfExists(dir);
                }
            } catch (IOException | RuntimeException ignored) {}
        }, "SpectralGI native cache");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = NativeBridge.class.getResourceAsStream(RESOURCE + name)) {
            if (in == null) throw new IOException("Missing mod resource " + RESOURCE + name);
            return in.readAllBytes();
        }
    }

    public static native void init(byte[] ptx);
    public static native void atlas(int width, int height, ByteBuffer rgba);
    /** Replaces a rectangle of the atlas (RGBA bytes, the atlas row order): the next frame of an animated sprite. */
    public static native void atlasRegion(int x, int y, int width, int height, ByteBuffer rgba);
    /** LabPBR _s (spec) and _n (normal) RGBA8 atlases with the block atlas layout (row 0 = top). */
    public static native void pbrAtlas(int width, int height, ByteBuffer spec, ByteBuffer normal);
    public static native void section(int sx, int sy, int sz, ByteBuffer quads, int count);
    /** Traced entities: where the corners of the section's quads were one frame ago (12 floats per quad, section-local,
     *  the order of the quads just uploaded), for the motion of their pixels. count 0: unknown. */
    public static native void sectionPrevious(int sx, int sy, int sz, ByteBuffer positions, int count);
    /** Block-atlas rows per unit v (live entity textures appended below the block atlas); 0 = the whole atlas. */
    public static native void atlasRows(int rows);
    public static native void remove(int sx, int sy, int sz);
    public static native void reset();
    public static native double render(int glPbo, int width, int height, float[] camera,
                                       int flags, int bounces, int photonGrid);
    /** Loads an equirectangular Radiance .hdr environment (top row = zenith). */
    public static native void hdri(String path);
    /** Most recent adapted exposure multiplier (0 before the first frame completes). */
    public static native float exposure();
    /** Light look of the real-time display (post-process): bloom strength of strong light, night look of weak light
     *  (0 = off each). No renderer needed; applies from the next frame. */
    public static native void look(float bloom, float night);
    /** Vanilla terrain fade for live denoised frames. Equal start and end disable it. */
    public static native void terrainFog(float start, float end, boolean sphere, float r, float g, float b, float alpha, float aerial);
    /** Distance tiers of real-time tracing: beyond distance (blocks, 0 = none) paths keep at most bounces scattering
     *  vertices; band = width of the coverage fade at the traced radius (0 = automatic); lights = radius of the light
     *  table (blocks, at least 48 = the default without this call). */
    public static native void tiers(float distance, int bounces, float band, float lights);
    /** The same light look for offline PNGs (CPU, no renderer needed): rgb (3 floats per pixel, linear radiance) at
     *  `exposure` -> out (display-relative linear, 1 = display white). */
    public static native void lookImage(float[] rgb, int w, int h, float exposure, float bloom, float night, float[] out);
    /** Emitters in the light-sampling table after the last render (diagnostics and tests). */
    public static native int lightCount();
    /** Mean temporal history length (frames) of the last resolved frame, for QA. */
    public static native float historyLength();
    public static native void readback(ByteBuffer rgba);
    /** Same layout as the interop PBO: RGBA8 followed by first-hit view depth (R32F). */
    static native void readbackFrame(ByteBuffer rgbaDepth);
    public static native void readLinear(ByteBuffer linearRgba);
    public static native void releasePbo(int glPbo);
    /** Configures DLSS Ray Reconstruction for an output size; returns {optimal w, h, min w, h, max w, h}, or null (see dlssStatus). */
    public static native int[] dlss(int outWidth, int outHeight, int quality);
    public static native String dlssStatus();
    /** Floating origin (blocks, X/Z): camera positions passed to render are relative to it. */
    public static native void origin(double x, double z);
    /** False after DLSS failed at run time (the renderer then uses the OptiX denoiser). */
    public static native boolean dlssActive();
    /** Loads the neural radiance cache training kernels (experimental). */
    public static native void nrcModule(byte[] ptx);
    /** Display and exposure CUDA kernels; without them the OptiX raygen versions run. */
    public static native void postModule(byte[] ptx);

    // ---- offline renderer (second native instance holding a snapshot scene)
    /** PTX of the offline module (path tracing + GPU BPT/VCM/PPM/SPPM/PSSMLT). */
    public static native void offlinePtx(byte[] ptx);
    public static native void offlineReset();
    public static native void offlineSection(int x, int y, int z, ByteBuffer quads, int count);
    public static native void offlineAtlas(int width, int height, ByteBuffer rgba);
    public static native void offlinePbr(int width, int height, ByteBuffer spec, ByteBuffer normal);
    public static native void offlineOrigin(double x, double z);
    /** Real-time renderer's normalised HDRI as {width, height, r, g, b, ...}, or null without one. */
    public static native float[] hdriData();
    /** Offline instance: the snapshot's normalised HDRI (rgb floats); width 0 or null clears it. */
    public static native void offlineHdri(int width, int height, float[] rgb);
    /** Offline instance: block atlas rows per unit v (entity textures appended below it); 0 = the whole atlas. */
    public static native void offlineAtlasRows(int rows);
    /** Offline instance: medium (material word, 0 air) around a point relative to the origin of the uploaded scene. */
    public static native int offlineMediumAt(float x, float y, float z);
    /** settings: see OfflineSettings.toNative(); camera blocks as CameraFrame (relative to the origin). */
    public static native void offlineBegin(int width, int height, float[] settings, float[] camera, float[] previous, boolean reset);
    public static native double offlineRender(int samples, int x, int y, int width, int height);
    /** Adaptive integrator: iterations per candidate and the last efficiency decision ("" for other integrators). */
    public static native String offlineAdaptive();
    /** Continue a paused job: its sums (r, g, b, n per pixel), pass count and iteration index (after offlineBegin). */
    public static native void offlineResume(java.nio.ByteBuffer sum, java.nio.ByteBuffer sumSq, java.nio.ByteBuffer albedo,
                                            java.nio.ByteBuffer normal, int pass, int iteration);
    /** Iterations run so far (bidirectional / Adaptive; the seed and radius index of the next one). */
    public static native int offlineIteration();
    public static native void offlineRead(ByteBuffer sum, ByteBuffer sumSq, ByteBuffer albedo, ByteBuffer normal, ByteBuffer motion);
    /** Ray Reconstruction post-process of cinema frames: from the next offlineBegin on, every pixel's filter centre moves by
     *  (shiftX, shiftY) pixels (the frame's jitter - .5) and, with guides, the specular albedo + roughness AOV is summed. */
    public static native void offlineFilm(float shiftX, float shiftY, boolean guides);
    /** The specular AOV sums (r, g, b specular albedo, roughness per pixel; counts as the albedo's w); zeros without guides. */
    public static native void offlineReadSpecular(ByteBuffer out);
    /** DLSS Ray Reconstruction on host frames (row 0 = top): colour rgba (pre-exposed), diffuse and specular albedo rgba,
     *  normal (world) + roughness rgba, linear view depth (1 float), motion to the previous frame (2 floats, render
     *  pixels) -> output rgba (outW x outH, pre-exposed). Input size: the optimal render size of the mode (see dlss). */
    public static native void rrDenoise(int width, int height, int outWidth, int outHeight, int quality, ByteBuffer color,
                                        ByteBuffer diffuse, ByteBuffer specular, ByteBuffer normals, ByteBuffer depth,
                                        ByteBuffer motion, float jitterX, float jitterY, float[] camera, float frameMs,
                                        float preExposure, boolean reset, ByteBuffer output);
    public static native void offlineClose();
    /** CPU workers (Embree) running the same offline integrator on the prepared scene; read adds their sums. */
    public static native void offlineCpuStart(int threads);
    public static native void offlineCpuStop();
    /** Completed CPU iterations (BPT/VCM/PPM/SPPM) or mutations per pixel (MLT); path tracing: passes. */
    public static native int offlineCpuPasses();
    /** The next offlineCpuStart continues at this many CPU passes (resumed checkpoint: new seeds, radius schedule goes on). */
    public static native void offlineCpuResume(int passes);
    /** GPU passes of the offline renderer: samples (PT), iterations (BPT/VCM/PPM/SPPM), mutations per pixel (MLT). */
    public static native int offlinePasses();
    /** Denoiser AOVs + motion from a separate GPU first-hit pass (CPU-only renders); the image is not touched. */
    public static native void offlineAov();
    /** Reservoir subsampling counts (GPU + CPU, this job): light vertices beyond 16, VCM vertex buffer regrown, MLT splats beyond 31, VCM copy beyond 16. */
    public static native int[] offlineOverflow();
    public static native void offlineCpuRead(ByteBuffer sum, ByteBuffer sumSq, ByteBuffer albedo, ByteBuffer normal);
    /** Intel Open Image Denoise (RT filter, HDR); float RGB buffers, albedo/normal optional (null). */
    public static native void denoiseOidn(int width, int height, ByteBuffer color, ByteBuffer albedo, ByteBuffer normal, ByteBuffer output);
    /** Cinema: the next offlineBegin of the Adaptive integrator starts 0 cold, 1 with the previous frame's guides and tile
     *  decisions (no measuring), 2 with its guides only (decides again). */
    public static native void offlineWarmAdaptive(int warm);
    /** OptiX temporal denoiser with 2x upscaling: float RGB w x h (renderer row order) -> 2w x 2h; keeps its own previous output. */
    public static native void denoiseUpscale(int width, int height, ByteBuffer color, ByteBuffer albedo, ByteBuffer normal, ByteBuffer motion,
                                             ByteBuffer output, boolean first);
    /** OptiX TEMPORAL_AOV denoiser for cinema frames: float3 colour/albedo/normal, float4 motion (previous pixel x, y,
     *  -, valid), previous denoised frame (null on the first frame), float3 output. */
    public static native void denoiseTemporal(int width, int height, ByteBuffer color, ByteBuffer albedo, ByteBuffer normal,
                                              ByteBuffer motion, ByteBuffer previous, ByteBuffer output, boolean first);
    public static native void close();
}
