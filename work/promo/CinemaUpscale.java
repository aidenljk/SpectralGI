import java.awt.image.BufferedImage;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;

/**
 * Post-process of a cinema render with frame-NNNNN.aov dumps (Cinema.writeAov): OptiX temporal denoiser with 2x
 * upscaling (TEMPORAL_UPSCALE2X: beauty + albedo + camera-space normal + flow) in frame order, then the real-time
 * display curve (filmic shoulder, sRGB) at one exposure for the whole clip (median of the recorded exposures x scale).
 * java -cp <jar>;. CinemaUpscale.java <render dir> <out dir> [exposure scale] [first] [count] [mode]
 * mode: oidnup (default: OIDN per frame, then the temporal 2x upscaler), up (the temporal 2x upscaler on the raw frame), plain (1x raw, tone-mapped only),
 * oidn (1x OIDN per frame, for comparison).
 * -Dclamp=k (default 4, 0 = off): isolated peaks - pixels whose luminance exceeds k x the brightest of their 8
 * neighbours - are scaled down to that before denoising (the upscaler keeps single bright pixels as detail and they
 * twinkle from frame to frame; multi-pixel highlights, edges and the glass's dispersion streaks are not touched).
 */
public final class CinemaUpscale {
    record Frame(int w, int h, float exposure, float[] beauty, float[] albedo, float[] normal, float[] motion) {}
    static final float CLAMP = Float.parseFloat(System.getProperty("clamp", "4"));

    static Frame read(Path file) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        int w = b.getInt(), h = b.getInt(); float e = b.getFloat(); int n = w * h;
        float[] beauty = new float[3 * n], albedo = new float[3 * n], normal = new float[3 * n], motion = new float[4 * n];
        b.asFloatBuffer().get(beauty); b.position(b.position() + 12 * n);
        b.asFloatBuffer().get(albedo); b.position(b.position() + 12 * n);
        b.asFloatBuffer().get(normal); b.position(b.position() + 12 * n);
        b.asFloatBuffer().get(motion);
        return new Frame(w, h, e, beauty, albedo, normal, motion);
    }

    static float exposureOf(Path file) throws Exception {
        try (var ch = java.nio.channels.FileChannel.open(file)) {
            ByteBuffer b = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN); ch.read(b, 0); return b.getFloat(8);
        }
    }

    static int despeckle(float[] rgb, int w, int h, float k) {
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

    /** The real-time display curve (RenderQueue.writePng), rows flipped (the renderer's first row is the bottom). */
    static void png(Path file, int w, int h, float[] rgb, float exposure) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            int i = 3 * ((h - 1 - y) * w + x), p = 0;
            for (int c = 0; c < 3; ++c) {
                float v = Math.max(0, rgb[i + c]) * exposure;
                float film = Math.min(1, Math.max(0, (v * (2.51f * v + .03f)) / (v * (2.43f * v + .59f) + .14f)));
                float g = film <= .0031308f ? 12.92f * film : (float)(1.055 * Math.pow(film, 1 / 2.4) - .055);
                p = p << 8 | Math.round(Math.min(1, Math.max(0, g)) * 255);
            }
            img.setRGB(x, y, p);
        }
        ImageIO.write(img, "png", file.toFile());
    }

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]), out = Path.of(a[1]);
        float scale = a.length > 2 ? Float.parseFloat(a[2]) : 1f;
        int first = a.length > 3 ? Integer.parseInt(a[3]) : 0;
        String mode = a.length > 5 ? a[5] : "oidnup";
        List<Path> files = new ArrayList<>();
        for (int f = first; ; ++f) {
            Path p = dir.resolve(String.format("frame-%05d.aov", f));
            if (!Files.exists(p)) break;
            files.add(p);
        }
        if (a.length > 4) files = files.subList(0, Math.min(files.size(), Integer.parseInt(a[4])));
        if (files.isEmpty()) throw new IllegalStateException("no frame-NNNNN.aov in " + dir);
        float[] ex = new float[files.size()];
        for (int i = 0; i < ex.length; ++i) ex[i] = exposureOf(files.get(i));
        float[] sorted = ex.clone(); Arrays.sort(sorted);
        float exposure = sorted[sorted.length / 2] * scale;
        System.out.printf("CinemaUpscale: %d frames, exposure %.4f (median %.4f, range %.4f..%.4f), mode %s%n", files.size(), exposure,
                sorted[sorted.length / 2], sorted[0], sorted[sorted.length - 1], mode);
        Files.createDirectories(out);
        Class<?> nb = Class.forName("dev.spectralgi.NativeBridge");
        nb.getMethod("load").invoke(null);
        Class<?> nd = Class.forName("dev.spectralgi.NativeDenoise");
        Method up = nd.getDeclaredMethod("upscale", int.class, int.class, float[].class, float[].class, float[].class, float[].class, boolean.class);
        up.setAccessible(true);
        Class<?> rq = Class.forName("dev.spectralgi.RenderQueue");
        Method oidn = rq.getDeclaredMethod("denoise", int.class, int.class, float[].class, float[].class, float[].class);
        oidn.setAccessible(true);
        ExecutorService writers = Executors.newFixedThreadPool(6);
        List<Future<?>> pending = new ArrayList<>();
        long t0 = System.nanoTime();
        for (int i = 0; i < files.size(); ++i) {
            Frame f = read(files.get(i));
            float[] shown; int w = f.w(), h = f.h();
            int clamped = despeckle(f.beauty(), w, h, CLAMP);
            if (i % 24 == 0) System.out.printf("  frame %d: %d isolated peaks clamped (k = %.1f)%n", i, clamped, CLAMP);
            switch (mode) {
                case "plain" -> shown = f.beauty();
                case "oidn" -> shown = (float[])oidn.invoke(null, w, h, f.beauty(), f.albedo(), f.normal());
                case "oidnup" -> {          // OIDN per frame (clean), then the temporal upscaler (stable over time, 2x)
                    float[] clean = (float[])oidn.invoke(null, w, h, f.beauty(), f.albedo(), f.normal());
                    shown = (float[])up.invoke(null, w, h, clean, f.albedo(), f.normal(), f.motion(), i == 0); w *= 2; h *= 2;
                }
                default -> { shown = (float[])up.invoke(null, w, h, f.beauty(), f.albedo(), f.normal(), f.motion(), i == 0); w *= 2; h *= 2; }
            }
            final float[] img = shown; final int ww = w, hh = h;
            final Path target = out.resolve(String.format("frame-%05d.png", first + i));
            pending.add(writers.submit(() -> { png(target, ww, hh, img, exposure); return null; }));
            if (i % 24 == 0) System.out.printf("  frame %d/%d  %.1f s%n", i, files.size(), (System.nanoTime() - t0) * 1e-9);
        }
        for (Future<?> p : pending) p.get();
        writers.shutdown();
        System.out.printf("CinemaUpscale done: %d frames in %.1f s -> %s%n", files.size(), (System.nanoTime() - t0) * 1e-9, out);
        nb.getMethod("offlineClose").invoke(null); nb.getMethod("close").invoke(null);
    }
}
