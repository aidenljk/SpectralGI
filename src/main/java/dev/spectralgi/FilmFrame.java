package dev.spectralgi;

import dev.spectralgi.api.GraphicsProgram;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * A scene-linear cinema frame. Planes are mutable, bottom row first. The normal is in camera space.
 * Motion groups previous pixel x/y, view depth and validity. Old plain films have no camera.
 * A non-null specRough (specular RGB and roughness) indicates a jittered RR01 frame.
 *
 * The legacy header, four planes and optional RR01 block are byte-compatible. CAM1 appends
 * the full camera, including environment and graphics program. No game or native code runs on load.
 */
public record FilmFrame(int w, int h, float exposure, float[] beauty, float[] albedo, float[] normal,
                        float[] motion, float jx, float jy, float[] camera, float[] specRough) {
    private static final int RR = 0x31305252, CAM = 0x314d4143;  // RR01, CAM1 (little endian)
    private static final int BASE = SceneSnapshot.BASE_CAMERA;

    public boolean jittered() { return specRough != null; }

    public GraphicsProgram program() {
        return camera == null ? GraphicsProgram.EMPTY : GraphicsProgram.embedded(camera);
    }

    /**
     * Composite the optional frame-NNNNN-weather.exr companion after reconstruction.
     * The input and result use bottom-up scene-linear RGB. Returns the input itself
     * when no layer is present. No image in the reconstruction history is modified.
     */
    public float[] compositeWeather(Path source, float[] clean, int width, int height) throws IOException {
        String name = source.getFileName().toString();
        int i = name.lastIndexOf('.');
        Path path = source.resolveSibling((i > 0 ? name.substring(0, i) : name) + "-weather.exr");
        if (java.nio.file.Files.notExists(path)) return clean;
        FilmImage weather = FilmImage.weather(path);
        if (weather.width() != w || weather.height() != h)
            throw new IOException("Mismatched weather layer " + path);
        return new FilmImage(width, height, 3, clean).withUpscaledWeather(weather).pixels();
    }

    /** Display the post-processed film with its captured program. The input is not modified.
     *  Call NativeBridge.loadProcessing() for a pack, the light look or perceptual display. */
    public float[] develop(float[] linear, int width, int height, float gain, boolean look) {
        return develop(linear, width, height, gain, look, null);
    }

    /** Develop a recorded frame with its optional single-channel water-path guide. */
    public float[] develop(Path source, float[] linear, int width, int height, float gain, boolean look) throws IOException {
        FilmImage guide = null;
        if (WaterPath.requested(camera)) {
            String name = source.getFileName().toString();
            int i = name.lastIndexOf('.');
            Path path = source.resolveSibling((i > 0 ? name.substring(0, i) : name) + "-water-path.exr");
            if (!java.nio.file.Files.notExists(path)) {
                guide = FilmImage.waterPath(path);
                if (guide.width() != w || guide.height() != h)
                    throw new IOException("Mismatched water path " + path);
            }
        }
        return develop(linear, width, height, gain, look, guide);
    }

    private float[] develop(float[] linear, int width, int height, float gain, boolean look, FilmImage guide) {
        if (width <= 0 || height <= 0 || (long)width * height != linear.length / 3 || linear.length % 3 != 0
                || !Float.isFinite(gain) || gain < 0) throw new IllegalArgumentException("Invalid display film");
        return RenderQueue.displayLinear(linear, width, height, gain, look, camera, WaterPath.resample(guide, width, height),
                Look.surfaces(width, height, look, camera, albedo, normal, w, h));
    }

    /** Denoise the frame without changing its planes. Load NativeBridge first. */
    public float[] denoise() {
        return RenderQueue.denoise(w, h, beauty, albedo, normal, camera);
    }

    /** Denoise using the matching stellar companion of an unedited AOV, if available. */
    public float[] denoise(Path source) throws IOException {
        var raw = new FilmImage(w, h, 3, beauty);
        return RenderQueue.denoise(w, h, beauty, albedo, normal, camera, StarGuide.read(source, raw));
    }

    /** Reconstruct 2x from this frame or its denoised version. Call in sequence on a dedicated
     *  offline renderer. Start a fresh history on cuts or changes of detector. */
    public float[] upscale(float[] input, boolean first) {
        return NativeDenoise.upscale(w, h, input, albedo, normal, motion, first, FilmSpace.spectral(camera));
    }

    /** Optional isolated peak removal on the working beauty plane. Disabled for k <= 0. */
    public int despeckle(float k) {
        float[] rgb = beauty;
        if (!(k > 0)) return 0;
        float[] y = new float[w * h];
        for (int i = 0; i < w * h; ++i) y[i] = .2126f * rgb[3 * i] + .7152f * rgb[3 * i + 1] + .0722f * rgb[3 * i + 2];
        int changed = 0;
        for (int j = 1; j < h - 1; ++j) for (int i = 1; i < w - 1; ++i) {
            int c = j * w + i; float m = 0;
            for (int dj = -1; dj <= 1; ++dj) for (int di = -1; di <= 1; ++di) if (di != 0 || dj != 0) m = Math.max(m, y[c + dj * w + di]);
            float limit = k * Math.max(m, 1e-4f);
            if (y[c] > limit) { float s = limit / y[c]; rgb[3 * c] *= s; rgb[3 * c + 1] *= s; rgb[3 * c + 2] *= s; ++changed; }
        }
        return changed;
    }

    /** Store a bottom-up, display-linear image with the renderer's filmic curve and atomic publication. */
    public static void writePng(Path file, int w, int h, float[] display) throws IOException {
        if (display.length != RenderIO.bytes(w, h, 12) / 4) throw new IOException("Wrong display size");
        RenderQueue.writePng(file, w, h, display, 1f);
    }

    private static void validateCamera(float[] values) throws IOException {
        SceneSnapshot.cameraSize(values.length);
        for (float f : values) if (!Float.isFinite(f)) throw new IOException("Invalid film camera");
        try { GraphicsProgram.embedded(values); }
        catch (IllegalArgumentException e) { throw new IOException("Invalid film program", e); }
    }

    private static void validateJitter(float x, float y) throws IOException {
        if (!(x >= 0 && x <= 1 && y >= 0 && y <= 1)) throw new IOException("Invalid film jitter");
    }

    private static ByteBuffer buffer() {
        return ByteBuffer.allocate(RenderIO.CHUNK).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void plane(DataOutputStream out, ByteBuffer b, float[] a, int n) throws IOException {
        if (a != null && a.length < n) throw new IOException("Short film plane");
        if (a == null) Arrays.fill(b.array(), (byte)0);
        for (int i = 0; i < n; ) {
            int k = Math.min(n - i, b.capacity() / 4);
            if (a != null) b.clear().asFloatBuffer().put(a, i, k);
            out.write(b.array(), 0, 4 * k);
            i += k;
        }
    }

    /** Publish the complete frame in one rename. A missing motion plane is stored as invalid motion. */
    public void write(Path path) throws IOException {
        int n = RenderIO.bytes(w, h, 16) / 16;
        if (!Float.isFinite(exposure) || beauty == null || albedo == null || normal == null)
            throw new IOException("Incomplete film frame");
        if (camera != null) validateCamera(camera);
        if (jittered()) {
            if (camera == null) throw new IOException("Missing RR camera");
            validateJitter(jx, jy);
        }
        RenderIO.replace(path, false, out -> {
            var b = buffer();
            out.write(b.putInt(w).putInt(h).putFloat(exposure).array(), 0, 12);
            plane(out, b, beauty, 3*n);
            plane(out, b, albedo, 3*n);
            plane(out, b, normal, 3*n);
            plane(out, b, motion, 4*n);
            if (jittered()) {
                out.write(b.clear().putInt(RR).putFloat(jx).putFloat(jy).array(), 0, 12);
                plane(out, b, camera, BASE);
                plane(out, b, specRough, 4*n);
            }
            if (camera != null && (!jittered() || camera.length > BASE)) {
                out.write(b.clear().putInt(CAM).putInt(camera.length).array(), 0, 8);
                plane(out, b, camera, camera.length);
            }
        });
    }

    private static ByteBuffer take(FileChannel file, ByteBuffer b, int bytes) throws IOException {
        b.clear().limit(bytes);
        while (b.hasRemaining()) if (file.read(b) < 0) throw new EOFException("Truncated film");
        return b.flip();
    }

    private static float[] plane(FileChannel file, ByteBuffer b, int n) throws IOException {
        float[] a = new float[n];
        for (int i = 0; i < n; ) {
            int k = Math.min(n - i, b.capacity() / 4);
            take(file, b, 4*k).asFloatBuffer().get(a, i, k);
            i += k;
        }
        return a;
    }

    /** Inspect the layout, jitter and camera before allocating any image plane. */
    private static FilmFrame load(Path path, boolean planes) throws IOException {
        try (var file = FileChannel.open(path)) {
            var b = take(file, buffer(), 12);
            int w = b.getInt(), h = b.getInt(), n = RenderIO.bytes(w, h, 16) / 16;
            float e = b.getFloat();
            if (!Float.isFinite(e)) throw new IOException("Invalid film exposure");
            long size = file.size(), end = 12 + 52L*n, spec = 0;
            if (size < end) throw new EOFException("Incomplete film");
            float[] camera = null;
            float jx = .5f, jy = .5f;
            if (size > end) {
                file.position(end);
                int marker = take(file, b, 4).getInt();
                if (marker == RR) {
                    jx = take(file, b, 8).getFloat();
                    jy = b.getFloat();
                    validateJitter(jx, jy);
                    camera = plane(file, b, BASE);
                    spec = file.position();
                    end = spec + 16L*n;
                    if (size < end) throw new EOFException("Incomplete RR film");
                    if (size > end) marker = take(file.position(end), b, 4).getInt();
                }
                if (size > end) {
                    if (marker != CAM) throw new IOException("Unexpected film extension");
                    int count = SceneSnapshot.cameraSize(take(file, b, 4).getInt());
                    if (size != end + 8 + 4L*count) throw new IOException("Invalid film extension length");
                    float[] full = plane(file, b, count);
                    if (camera != null && !Arrays.equals(camera, 0, BASE, full, 0, BASE))
                        throw new IOException("Conflicting film cameras");
                    camera = full;
                }
                if (camera != null) validateCamera(camera);
            }
            if (!planes) return new FilmFrame(w, h, e, null, null, null, null, jx, jy, camera,
                    spec != 0 ? new float[0] : null);
            file.position(12);
            return new FilmFrame(w, h, e, plane(file, b, 3*n), plane(file, b, 3*n), plane(file, b, 3*n),
                    plane(file, b, 4*n), jx, jy, camera, spec != 0 ? plane(file.position(spec), b, 4*n) : null);
        }
    }

    public static FilmFrame read(Path file) throws IOException { return load(file, true); }
    static FilmFrame metadata(Path file) throws IOException { return load(file, false); }
    public static float exposureOf(Path file) throws IOException { return load(file, false).exposure(); }
    public static boolean completeRr(Path file) throws IOException {
        try { return load(file, false).jittered(); }
        catch (EOFException incomplete) { return false; }
    }
}
