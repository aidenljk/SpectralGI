package dev.spectralgi;

import dev.spectralgi.api.GraphicsProgram;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;

/** JNI entry points. All OpenGL interop calls belong on the thread owning the GL context. */
public final class NativeBridge {
    /** Use four continuous wavelengths per live path. Replaces RGB-only reservoir, cache and photon passes. */
    public static final int SPECTRAL_WALK = 1024;
    /** Optional live spectrum flags. Choose at most one. Both retain the complete wavelength
     * packet and the path length cap. Reference mode and a custom roulette stage ignore them. */
    public static final int SPECTRAL_BALANCED = 2048, SPECTRAL_FAST = 4096;
    private static final String RESOURCE = "/native/windows-x86_64/";
    // The program registry and cold compiles outlive a scene and individual
    // world loads. Keep each read-only mapping for the lifetime of this JNI
    // library. Neither world resets nor repeated load() calls replace it.
    private static final Program LIVE = new Program("pathtrace.sgm",128 << 20);
    private static final Program OFFLINE = new Program("offline.sgm",192 << 20);
    private static final class Program {
        final String name;
        final int limit;
        private ByteBuffer view;
        Program(String name,int limit) { this.name=name; this.limit=limit; }

        byte[] copy() throws IOException, NoSuchAlgorithmException {
            return NativeCache.readProgram(file -> NativeBridge.class.getResourceAsStream(RESOURCE + file),name,limit);
        }

        ByteBuffer mapping() throws NoSuchAlgorithmException {
            if (view != null) return view;
            if (Boolean.getBoolean("spectralgi.memoryPrograms")) return null;
            try {
                view = NativeCache.mapProgram(file -> NativeBridge.class.getResourceAsStream(RESOURCE + file),name,limit);
            } catch (IOException | UnsupportedOperationException unavailable) {
                // Some headless jobs have read-only or non-mappable working directories.
                System.getLogger("SpectralGI").log(System.Logger.Level.WARNING,
                        "Loading " + name + " in memory because the program cache is unavailable",unavailable);
            }
            return view;
        }
    }
    private static boolean libraryLoaded, offlineProgramsLoaded, celestialLoaded;
    private NativeBridge() {}

    /**
     * Offline rendering without a world (title screen queue): the native library and the programs the offline
     * instance compiles, without creating the real-time renderer (load() does that when a world starts).
     */
    public static synchronized void loadOffline() {
        if (offlineProgramsLoaded) return;
        try {
            loadLibrary();
            loadCelestialData();
            ByteBuffer live = LIVE.mapping(), offline = OFFLINE.mapping();
            if (live != null && offline != null) registerMapped(live,offline,false);
            else offlineSetup(LIVE.copy(),OFFLINE.copy());
            offlineProgramsLoaded = true;
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not load the SpectralGI native renderer", e);
        }
    }

    private static native void offlineSetup(byte[] pipelinePtx, byte[] offlinePtx);
    private static native void registerMapped(ByteBuffer live,ByteBuffer offline,boolean startLive);

    public static synchronized void load() {
        try {
            loadLibrary();
            loadCelestialData();
            ByteBuffer live = LIVE.mapping();
            if (live != null) registerMapped(live,null,true);
            else init(LIVE.copy());
            try {
                nrcModule(resource("nrc.ptx"));
            } catch (RuntimeException | IOException e) {
                System.getLogger("SpectralGI").log(System.Logger.Level.WARNING, "Neural radiance cache unavailable", e);
            }
            try {
                ByteBuffer offline = OFFLINE.mapping();
                if (offline != null) registerMapped(null,offline,false);
                else offlinePtx(OFFLINE.copy());
            } catch (RuntimeException | IOException e) {
                System.getLogger("SpectralGI").log(System.Logger.Level.WARNING, "Offline programs unavailable", e);
            }
            try {
                postModule(resource("post.ptx"));
            } catch (RuntimeException | IOException e) {
                System.getLogger("SpectralGI").log(System.Logger.Level.WARNING, "Display kernels unavailable, using the OptiX fallback", e);
            }
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not load the SpectralGI native renderer", e);
        }
    }

    /** Load just the JNI image operations. No OptiX programs, Minecraft or GL context. */
    public static synchronized void loadProcessing() {
        try {
            loadLibrary();
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not load the SpectralGI film processor", e);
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
        NativeCache.load(name -> NativeBridge.class.getResourceAsStream(RESOURCE + name));
        libraryLoaded = true;
    }

    private static void loadCelestialData() throws IOException {
        if (celestialLoaded) return;
        celestialData(skyAsset("hyg.bin"), skyAsset("lunar.bin"), skyAsset("galaxy.bin"));
        celestialLoaded = true;
    }

    private static byte[] skyAsset(String file) throws IOException {
        try (InputStream in = NativeBridge.class.getResourceAsStream("/assets/spectralgi/" + file)) {
            if (in == null) throw new IOException("Missing sky data " + file);
            return in.readAllBytes();
        }
    }

    private static native void celestialData(byte[] catalogue, byte[] moon, byte[] galaxy);

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = NativeBridge.class.getResourceAsStream(RESOURCE + name)) {
            if (in == null) throw new IOException("Missing mod resource " + RESOURCE + name);
            return in.readAllBytes();
        }
    }

    public static native void init(byte[] ptx);
    public static native void atlas(int width, int height, ByteBuffer rgba);
    static native void atlasReserved(int width, int height, int entityRows, ByteBuffer rgba);
    /** Render thread. Sample the current block rows into a tightly packed caller-owned RGBA buffer. */
    static native void copyAlbedo(int width, int height, int x, int y, int w, int h, int step, ByteBuffer rgba);
    static native void copyPbr(int width, int height, ByteBuffer spec, ByteBuffer normal);
    /** Top-down RGBA8 albedo, specular and normal planes in one direct buffer. */
    static void uploadDetail(int x, int y, int side, ByteBuffer planes) {
        uploadDetailRows(x,y,side,planes,0,side);
    }
    /** Only stage a slot without live users. The final strip publishes all three planes together. */
    static native void uploadDetailRows(int x, int y, int side, ByteBuffer planes, int first, int rows);
    /** Replaces a rectangle of the atlas (RGBA bytes, the atlas row order): the next frame of an animated sprite. */
    public static native void atlasRegion(int x, int y, int width, int height, ByteBuffer rgba);
    /** An animation frame in a larger RGBA image. Row stride is in pixels. Source lifetime ends on return. */
    static native void atlasFrame(int x, int y, int width, int height, int stride, ByteBuffer rgba);
    /** LabPBR _s (spec) and _n (normal) RGBA8 atlases with the block atlas layout (row 0 = top). */
    public static native void pbrAtlas(int width, int height, ByteBuffer spec, ByteBuffer normal);
    static native void pbrTiles(int width, int height, int[] spec, ByteBuffer[] specSlabs, int specCount,
                                int[] normal, ByteBuffer[] normalSlabs, int normalCount);
    public static native void section(int sx, int sy, int sz, ByteBuffer quads, int count);
    /** Internal live terrain upload. Each 16-byte face is expanded before the GAS build. */
    static native void landscape(int sx, int sz, ByteBuffer faces, int count);
    static native void terrainEdge(int sx, int sz, int side, ByteBuffer distance);
    /** Traced entities: where the corners of the section's quads were one frame ago (12 floats per quad, section-local,
     *  the order of the quads just uploaded), for the motion of their pixels. count 0: unknown. */
    public static native void sectionPrevious(int sx, int sy, int sz, ByteBuffer positions, int count);
    /** Block-atlas rows per unit v (live entity textures appended below the block atlas); 0 = the whole atlas. */
    public static native void atlasRows(int rows);
    /** Six-ray medium probe on the current live scene, in render-relative
     * coordinates. Synchronizes the renderer. For headless camera paths. */
    public static native int liveMediumAt(float x, float y, float z);
    /** Request a geometry probe in renderAt or toNative, after the current
     * water surface is ready. This is a synchronous free-camera option. */
    public static final int PROBE_CAMERA = -1;
    /** Effective material of the last live frame or prepared offline film. */
    public static native int frameMedium(boolean offline);
    public static native void remove(int sx, int sy, int sz);
    public static native void reset();
    private static native boolean prepareStageBits(int flags, long mask);

    /**
     * Optional poll on the render thread. The first call schedules the OptiX
     * programs for this combination. Keep drawing the world while it returns
     * false. Calling render directly always waits for the requested program.
     * This hint neither installs a pack nor changes the active frame.
     */
    public static boolean prepareLive(int flags, GraphicsProgram program) {
        return prepareLive(flags, program, false);
    }

    /**
     * Set {@code preloadTransmission} to include the optional scalar program
     * in the poll for a dispersive spectral recording. The renderer still
     * has the inline fallback. Queue allocation depends on measured demand.
     * The hint never changes the active paths, camera, or temporal history.
     */
    public static boolean prepareLive(int flags, GraphicsProgram program, boolean preloadTransmission) {
        // Derived flags match the native archive reader.
        long mask = program.stageBits() | (program.readsPostImage() ? Long.MIN_VALUE : 0)
                | (program.readsWaterPath() ? 1L << 62 : 0);
        return prepareStageBits(preloadTransmission ? flags | (1 << 30) : flags, mask);
    }

    /** Original camera format. A submerged eye with no explicit medium uses the reference water. */
    public static double render(int glPbo, int width, int height, float[] camera,
                                int flags, int bounces, int photonGrid) {
        return renderAt(glPbo, width, height, camera, flags, bounces, photonGrid, 0);
    }
    /** Trace from the captured dielectric, including its full 24-bit biome tint. A local
     * displaced air-water boundary can override a water or air start. See SceneSnapshot.cameraMedium. */
    public static native double renderAt(int glPbo, int width, int height, float[] camera,
                                         int flags, int bounces, int photonGrid, int cameraMedium);
    /** Loads an equirectangular Radiance .hdr environment (top row = zenith). */
    public static native void hdri(String path);
    static native void realtimeHdri(int width, int height, float[] rgb);
    /** Most recent adapted exposure multiplier (0 before the first frame completes). */
    public static native float exposure();
    /** Low float word is the metered night strength, high word the dark adaptation factor. */
    static native long nightResponse();
    /** Light look of the real-time display (post-process): bloom strength of strong light, night look of weak light
     *  (0 = off each). No renderer needed; applies from the next frame. */
    public static native void look(float bloom, float night);
    /** Vanilla terrain fade for live denoised frames. Equal start and end disable it. */
    public static native void terrainFog(float start, float end, boolean sphere, float r, float g, float b, float alpha, float aerial);
    /** Distance tiers of real-time tracing: beyond distance (blocks, 0 = none) paths keep at most bounces scattering
     *  vertices. Band sets the coverage fade width at the traced radius (0 = automatic).
     *  Lights sets the per-axis reach of the light table from the current eight-block
     *  camera cell, in blocks (48 by default and at minimum). */
    public static native void tiers(float distance, int bounces, float band, float lights);
    /** Apply a recorded graphics program to a bottom-up, display-linear RGB image, in place. */
    public static void programPost(float[] camera, float[] rgb, int width, int height) {
        programPostWater(camera, rgb, width, height, null);
    }
    /** The same post stage with a bottom-up, one-float-per-pixel liquid distance plane. */
    public static native void programPostWater(float[] camera, float[] rgb, int width, int height, float[] water);
    /** The same light look for offline PNGs (CPU, no renderer needed): rgb (3 floats per pixel, linear radiance) at
     *  `exposure` -> out (display-relative linear, 1 = display white). */
    public static void lookImage(float[] rgb, int w, int h, float exposure, float bloom, float night, float[] out) {
        developImage(rgb, w, h, exposure, bloom, night, out, null);
    }
    /** Develop the same film using the recorded program and lens. The input stays linear and unmodified.
     *  The result feeds the legacy per-channel curve. With perceptual display enabled the native
     *  transform has already mapped the gamut and encoded its result for that curve. */
    public static void developImage(float[] rgb, int w, int h, float exposure, float bloom, float night,
                                    float[] out, float[] camera) {
        developImageWater(rgb, w, h, exposure, bloom, night, out, camera, null);
    }
    /** Supply one post guide sample in [0,64] per pixel, or null for an image without geometry. */
    public static void developImageWater(float[] rgb, int w, int h, float exposure, float bloom, float night,
                                         float[] out, float[] camera, float[] water) {
        developImageGuided(rgb, w, h, exposure, bloom, night, out, camera, water, null);
    }
    /** One bit per pixel marking surfaces in front of a possible lunar highlight. */
    static void developImageGuided(float[] rgb, int w, int h, float exposure, float bloom, float night,
                                   float[] out, float[] camera, float[] water, byte[] surfaces) {
        developLensImage(rgb,w,h,exposure,bloom,night,out,camera,water,surfaces,0);
    }
    static native void developLensImage(float[] rgb, int w, int h, float exposure, float bloom, float night,
                                        float[] out, float[] camera, float[] water, byte[] surfaces, float spread);
    /** Emitters in the light-sampling table after the last render (diagnostics and tests). */
    public static native int lightCount();
    /** Increments on every live light table rebuild within this renderer's lifetime. */
    public static native long lightRevision();
    /** Reference sample count, otherwise the last metered mean history length.
     * Returns -1 for DLSS and zero if no reconstruction is available. */
    public static native float historyLength();
    public static native void readback(ByteBuffer rgba);
    /** Same layout as the interop PBO. RGBA8 followed by first-hit view depth (R32F).
     * With sufficient capacity, physical skies append a 384 by 216 RGBA8 sky plate.
     * Partial coverage under volumetric clouds can append a further 384 by 216
     * RGBA16F atlas of nine cumulative cloud transfers for the raster ring.
     * For the complete layout reserve another 192 by 108 RGBA16F pixels.
     * With partial coverage, display-linear bloom follows the last active
     * plane (the sky when clouds are disabled). Reserve space for the
     * cloud atlas even when it is absent. The unused suffix is untouched. */
    public static native void readbackFrame(ByteBuffer rgbaDepth);
    public static native void readLinear(ByteBuffer linearRgba);

    /**
     * Copy the last live colour buffer after reconstruction, including DLSS
     * when active, before display grading and the precipitation overlay.
     * Values are signed, native-order linear RGB floats, bottom row first,
     * at the output size. The reconstruction filter can limit highlights.
     * This synchronizes the renderer only on request. Call on the render
     * thread after renderAt(), before resizing or resetting the scene.
     * Writes from the current buffer position and leaves its cursor unchanged.
     */
    public static void readReconstructed(ByteBuffer rgb, int width, int height) {
        if (rgb == null || !rgb.isDirect() || rgb.isReadOnly())
            throw new IllegalArgumentException("Expected a writable direct ByteBuffer");
        if (width <= 0 || height <= 0 || (long)width * height > rgb.remaining() / 12)
            throw new IllegalArgumentException("Invalid reconstructed RGB buffer size");
        copyReconstruction(rgb.slice(), width, height);
    }
    private static native void copyReconstruction(ByteBuffer rgb, int width, int height);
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
    /** Packed offline PTX modules, or one full PTX module compiled against the same native ABI. */
    public static native void offlinePtx(byte[] ptx);
    public static native void offlineReset();
    public static native void offlineSection(int x, int y, int z, ByteBuffer quads, int count);
    public static native void offlineAtlas(int width, int height, ByteBuffer rgba);
    /** Recording texture update. The block atlas and its material maps stay in place. */
    static native void offlineAtlasRegion(int x, int y, int width, int height, ByteBuffer rgba);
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
    /** Borrow the queue's scene until the provider session closes. */
    static native dev.spectralgi.api.RayScene offlineRayFrame(int width, int height, float[] settings,
            float[] camera, float[] previous, double originX, double originZ);
    /** settings: see OfflineSettings.toNative(); camera blocks as CameraFrame (relative to the origin). */
    public static native void offlineBegin(int width, int height, float[] settings, float[] camera, float[] previous, boolean reset);
    public static native double offlineRender(int samples, int x, int y, int width, int height);
    /** Fixed crop on a fresh GPU path film. Native rows are bottom-up. */
    static native double offlineDetail(int samples, int x, int y, int width, int height, ByteBuffer sum, ByteBuffer sq);
    /** Adaptive integrator: iterations per candidate and the last efficiency decision ("" for other integrators). */
    public static native String offlineAdaptive();
    /** True for a guided camera-only Adaptive frame, including automatic water and canopy selection. */
    public static native boolean offlineCameraAdaptive();
    /** Legacy continuation without the original depth and flow. Use offlineResumeFilm for a complete photo. */
    public static void offlineResume(ByteBuffer sum, ByteBuffer sumSq, ByteBuffer albedo, ByteBuffer normal,
                                     int pass, int iteration) {
        offlineResumeFilm(sum, sumSq, albedo, normal, null, pass, iteration);
    }
    /** After a fresh offlineBegin, restore the five offlineRead planes and GPU counters.
     * A null plane stays untouched. The first positive view depth owns the complete motion vector. */
    public static native void offlineResumeFilm(ByteBuffer sum, ByteBuffer sumSq, ByteBuffer albedo, ByteBuffer normal,
                                                ByteBuffer motion, int pass, int iteration);
    /** Iterations run so far (bidirectional / Adaptive; the seed and radius index of the next one). */
    public static native int offlineIteration();
    static native float[] offlineStarGuide();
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
    /** First unused CPU sample index, including partial passes, at the last offlineCpuRead. */
    public static native int offlineCpuNextSeed();
    /** Fully published CPU passes this run, as of offlineCpuRead. */
    public static native int offlineCpuSnapshotPasses();
    /** Reserve fresh seeds. Limit is the number of new passes (0 for unlimited). */
    public static native void offlineCpuSchedule(int seed, int limit);
    /** The next offlineCpuStart continues at this many CPU passes (resumed checkpoint: new seeds, radius schedule goes on). */
    public static native void offlineCpuResume(int passes);
    /** GPU passes of the offline renderer: samples (PT), iterations (BPT/VCM/PPM/SPPM), mutations per pixel (MLT). */
    public static native int offlinePasses();
    /** Denoiser AOVs + motion from a separate GPU first-hit pass (CPU-only renders); the image is not touched. */
    public static native void offlineAov();
    /** Scene-linear, premultiplied RGBA32F detector layer. Call after offlineBegin. The unbiased path
     * accumulation remains unmodified. Returns false for dry frames, disabled weather or underwater. */
    public static native boolean offlinePrecipitation(ByteBuffer layer);
    static native void offlineWaterPath(int width, int height, ByteBuffer distances);
    /** Storage counters for this job. Light vertices beyond 16, photon map replays, MLT splats beyond 31 and VCM connections beyond 16. */
    public static native int[] offlineOverflow();
    /** Adds the entire published CPU film to each supplied RGBA32F buffer. Use zeroed
     *  buffers for a CPU-only snapshot or fresh GPU sums for a combined snapshot. */
    public static native void offlineCpuRead(ByteBuffer sum, ByteBuffer sumSq, ByteBuffer albedo, ByteBuffer normal);
    static native void filmTransform(ByteBuffer image, int channels, boolean customSensor, boolean inverse);
    /** Intel Open Image Denoise (RT filter, HDR); float RGB buffers, albedo/normal optional (null). */
    public static native void denoiseOidn(int width, int height, ByteBuffer color, ByteBuffer albedo, ByteBuffer normal, ByteBuffer output);
    /** Signed spectral film in linear RGB. The detector may supply any nonnegative XYZ response.
     *  Colour, albedo and normal inputs are read-only. Buffers have the same layout as denoiseOidn. */
    public static native void denoiseSpectralOidn(int width, int height, ByteBuffer color, ByteBuffer albedo,
                                                  ByteBuffer normal, ByteBuffer output, boolean customSensor);
    /** Cinema: the next offlineBegin of the Adaptive integrator starts 0 cold, 1 with the previous frame's guides and tile
     *  decisions (no measuring), 2 with its guides only (decides again). Resumes, a different film size or a
     *  change of estimator start with fresh measurements. */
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
