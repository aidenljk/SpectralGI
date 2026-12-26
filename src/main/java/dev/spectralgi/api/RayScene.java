package dev.spectralgi.api;

import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;

import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Objects;

import dev.spectralgi.api.RayBatch.Vec3;

/**
 * An immutable scene for an external spectral integrator. Usable headlessly.
 * Scenes opened directly own a GPU acceleration structure. Close them after use.
 * The queue owns frames passed to providers. Do not retain or close them. No OpenGL context or Minecraft classes are required.
 * Coordinates use the snapshot's floating origin, in blocks.
 */
public final class RayScene implements AutoCloseable {
    /** Positive fog density overrides the recorded layer. Zero uses the capture,
     * which is clear on legacy cameras. Disabling volumes bypasses both. */
    public record Options(boolean glassDispersion, boolean waterDispersion, boolean volumes,
                          float fogDensity, float fogHeight, float fogFalloff,
                          float fogAnisotropy, float waterTurbidity) {
        public static final Options DEFAULT = new Options(true, true, true, 0, 64, 8, .75f, .012f);
        public Options {
            new HeightFog(fogDensity, fogHeight, fogFalloff, fogAnisotropy);
            if (!(waterTurbidity >= 0 && waterTurbidity <= 10))
                throw new IllegalArgumentException("Invalid water turbidity");
        }
        private float[] pack(Lens lens) {
            float[] medium = {glassDispersion ? 1 : 0, waterDispersion ? 1 : 0, volumes ? 1 : 0,
                    fogDensity, fogHeight, fogFalloff, fogAnisotropy, waterTurbidity};
            if (!lens.enabled()) return medium;
            float[] out = java.util.Arrays.copyOf(medium, 14);
            out[8] = lens.focus();
            out[9] = lens.fNumber();
            out[10] = lens.sensorWidth();
            out[11] = lens.blades();
            out[12] = lens.bladeAngle();
            out[13] = lens.squeeze();
            return out;
        }
    }

    private static final Cleaner CLEANER = Cleaner.create();

    private static final class State implements Runnable {
        private long id;
        @Override public void run() {
            if (id != 0) release(id);
            id = 0;
        }
    }

    private final State state = new State();
    private final Cleaner.Cleanable cleanup;
    private final float[] camera;
    private final int cameraMedium;
    private final double originX, originZ;
    private WavelengthSampler sampler;

    public static RayScene open(SceneSnapshot scene) { return open(scene, Options.DEFAULT); }
    public static RayScene open(SceneSnapshot scene, Options options) {
        return open(scene, options, Lens.PINHOLE);
    }

    /** Use the given aperture for precipitation. The integrator still supplies
     * each primary ray, including its own pupil sample, to the batch. */
    public static RayScene open(SceneSnapshot scene, Options options, Lens lens) {
        return new RayScene(Objects.requireNonNull(scene), Objects.requireNonNull(options), Objects.requireNonNull(lens));
    }

    // Called by NativeBridge.offlineRayFrame. Releasing a frame invalidates
    // this handle only. The animation can keep the scene resident.
    private RayScene(long handle, double x, double z, float[] view, int medium) {
        originX = x;
        originZ = z;
        camera = view.clone();
        cameraMedium = medium;
        camera[19] = (medium & 255) == 3 ? 1 : 0;
        cleanup = CLEANER.register(this, state);
        state.id = handle;
    }

    /** Read a copy of the current view, environment and installed graphics program. */
    public float[] camera() { return camera.clone(); }

    private RayScene(SceneSnapshot scene, Options options, Lens lens) {
        originX = scene.originX;
        originZ = scene.originZ;
        camera = scene.camera.clone();
        if (scene.spec != null && (scene.pbrW != scene.atlasW || scene.pbrH != scene.atlasH))
            throw new IllegalArgumentException("Material maps must match the atlas");
        int count = scene.sections.size();
        ByteBuffer[] data = new ByteBuffer[count];
        int[] entries = new int[Math.multiplyExact(count, 4)];
        for (int i = 0; i < count; i++) {
            SceneSnapshot.Section s = scene.sections.get(i);
            entries[i * 4] = s.x();
            entries[i * 4 + 1] = s.y();
            entries[i * 4 + 2] = s.z();
            entries[i * 4 + 3] = s.count();
            data[i] = s.quads();
        }
        NativeBridge.loadOffline();
        cleanup = CLEANER.register(this, state);
        state.id = create(originX, originZ, camera, scene.cameraMedium, options.pack(lens),
                scene.atlasW, scene.atlasH, scene.atlasUvRows, scene.atlas, scene.spec, scene.normal,
                scene.hdriW, scene.hdriH, scene.hdri, entries, data);
        cameraMedium = resolvedMedium(state.id);
        camera[19] = (cameraMedium & 255) == 3 ? 1 : 0;
        Reference.reachabilityFence(this);
    }

    /** Immutable packet proposal for this scene, including the wavelength stage. */
    public synchronized WavelengthSampler wavelengths() {
        if (state.id == 0) throw new IllegalStateException("Ray scene is closed");
        try {
            if (sampler == null) sampler = new WavelengthSampler(rules(state.id));
            return sampler;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /** Effective packed material at the pupil, including displaced water
     * and dry hulls. Unlike probeEyeMedium(), this uses the same starting
     * state as primary() and respects explicit glass and ice captures. */
    public int cameraMedium() { return cameraMedium; }

    public double originX() { return originX; }
    public double originZ() { return originZ; }
    public Vec3 eye() { return new Vec3(camera[0], camera[1], camera[2]); }

    /**
     * Estimate the material at the eye by voting across six axis rays. Incomplete
     * or open geometry can give a wrong answer. This never changes the view.
     */
    public int probeEyeMedium() {
        var rays = new RayBatch(1);
        int ray = rays.mediumAt(eye());
        trace(rays);
        return rays.get(ray).medium();
    }

    /** Pinhole direction in normalized film coordinates with (0,0) at bottom left. */
    public Vec3 direction(float u, float v) {
        float x = (2 * u - 1) * camera[12] * camera[13], y = (2 * v - 1) * camera[12];
        return Lens.offset(camera, 3, x, y).unit();
    }

    /** Normalized film coordinates, two independent variates for the pupil. */
    public Lens.Ray cameraRay(float u, float v, Lens lens, double pupilU, double pupilV) {
        return lens.ray(camera, (2 * u - 1) * camera[12] * camera[13], (2 * v - 1) * camera[12], pupilU, pupilV);
    }

    /** Start in the lens plane through the eye. The pupil must lie entirely in the captured eye's medium. */
    public int primary(RayBatch batch, Lens.Ray ray, float nm, int seed, int flags) {
        return batch.primary(ray.origin(), ray.direction(), nm, seed, flags);
    }

    /** Start at the captured eye, including cloud and atmospheric sources and the corrected camera medium. */
    public int primary(RayBatch batch, Vec3 direction, float nm, int seed, int flags) {
        return batch.primary(eye(), direction, nm, seed, flags);
    }

    /** Synchronous. Submissions on a scene and closing the scene are serialized. */
    public synchronized void trace(RayBatch batch) {
        if (state.id == 0) throw new IllegalStateException("Ray scene is closed");
        try {
            batch.trace(state.id);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /**
     * Premultiplied, scene-linear RGBA precipitation for the recorded
     * view and current lens, bottom row first. The default aperture
     * is a pinhole. Returns null when inactive. The resulting buffer
     * belongs to the caller and may outlive the scene.
     */
    public synchronized FloatBuffer precipitation(int width, int height) {
        if (state.id == 0) throw new IllegalStateException("Ray scene is closed");
        if (width < 1 || height < 1 || width > 32768 || height > 32768 ||
                (long)width * height > Integer.MAX_VALUE / 16)
            throw new IllegalArgumentException("Invalid weather layer dimensions");
        ByteBuffer data = ByteBuffer.allocateDirect(width * height * 16).order(ByteOrder.nativeOrder());
        try {
            return weather(state.id, width, height, data) ? data.asFloatBuffer() : null;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /**
     * Bottom-up pinhole distance through the first visible stretch of water, in blocks.
     * Follows up to four smooth transmissions through glass or other dielectrics.
     * A dry pixel reads zero. Open water and paths over 64 blocks read 64.
     * This independent display guide does not advance the renderer's sample stream.
     */
    public synchronized FloatBuffer waterPath(int width, int height) {
        if (state.id == 0) throw new IllegalStateException("Ray scene is closed");
        if (width < 1 || height < 1 || width > 32768 || height > 32768 ||
                (long)width * height > Integer.MAX_VALUE / Float.BYTES)
            throw new IllegalArgumentException("Invalid water path dimensions");
        ByteBuffer data = ByteBuffer.allocateDirect(width * height * Float.BYTES).order(ByteOrder.nativeOrder());
        try {
            traceWaterPath(state.id, width, height, data);
            return data.asFloatBuffer();
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    @Override public synchronized void close() { cleanup.clean(); }

    private static native long create(double x, double z, float[] camera, int medium, float[] options,
                                      int aw, int ah, int rows, ByteBuffer atlas, ByteBuffer spec, ByteBuffer normal,
                                      int hw, int hh, float[] hdri, int[] metadata, ByteBuffer[] sections);
    static native void submit(long id, int size, ByteBuffer input, ByteBuffer output);
    private static native int resolvedMedium(long id);
    private static native float[] rules(long id);
    private static native boolean weather(long id, int width, int height, ByteBuffer data);
    private static native void traceWaterPath(long id, int width, int height, ByteBuffer data);
    private static native void release(long id);
}
