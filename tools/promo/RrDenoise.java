import dev.spectralgi.NativeBridge;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;

/**
 * DLSS Ray Reconstruction as the denoiser of an offline cinema render: frames rendered with
 * -Dspectralgi.cinemaRr=<scale> -Dspectralgi.cinemaAov=true (Cinema: one Halton sub-pixel jitter per frame, the whole
 * film shifted by it for every technique; the .aov dumps carry the jitter, the camera block and the specular albedo /
 * roughness guides) go through the same RR feature the real-time renderer uses, in frame order (temporal), then the
 * real-time display curve at one exposure for the whole clip (median of the recorded exposures x scale).
 * java --enable-native-access=ALL-UNNAMED -cp <jar> RrDenoise.java <render dir> <out dir> [exposure scale] [first] [count]
 *   -Dquality=5     NGX mode: 5 DLAA (default, output = input size), 2 Quality, 1 Balanced, 0 Performance, 3 Ultra Performance
 *   -Dout=WxH       output size (required unless DLAA); the frames must have the mode's optimal render size
 *   -Dfps=24        frame time given to RR
 *   -Dclamp=0       isolated peaks above k x the brightest of their 8 neighbours scaled down first (0 = off)
 *   -Dlimit=64      exposed radiance cap of the colour input (the real-time pass clamps at 64 as well; 0 = off)
 *   -Dsplit=true    also write a side-by-side "raw | RR" PNG per frame (split-NNNNN.png, input size per half)
 * Guides follow the real-time pass (pathtrace.cu writeDlssGuides): rows top first, world normals with roughness in
 * alpha, linear view depth (1e4 for the sky), motion = previous position - jittered sample position (render pixels,
 * y down), jitter handed to NGX as (.5 - jx, jy - .5).
 */
public final class RrDenoise {
    static final int RR_MAGIC = 0x31305252, CAMERA_FLOATS = 32;

    record Frame(int w, int h, float exposure, float[] beauty, float[] albedo, float[] normal, float[] motion,
                 float jx, float jy, float[] camera, float[] specRough) {}

    static Frame read(Path file) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        int w = b.getInt(), h = b.getInt(); float e = b.getFloat(); int n = w * h;
        float[] beauty = new float[3 * n], albedo = new float[3 * n], normal = new float[3 * n], motion = new float[4 * n];
        FloatBuffer f = b.asFloatBuffer();
        f.get(beauty); f.get(albedo); f.get(normal); f.get(motion);
        b.position(12 + 4 * 13 * n);
        if (b.remaining() < 12 || b.getInt() != RR_MAGIC)
            throw new IllegalStateException(file + " has no Ray Reconstruction data (render with -Dspectralgi.cinemaRr=1 -Dspectralgi.cinemaAov=true)");
        float jx = b.getFloat(), jy = b.getFloat();
        float[] camera = new float[CAMERA_FLOATS], spec = new float[4 * n];
        f = b.asFloatBuffer(); f.get(camera); f.get(spec);
        return new Frame(w, h, e, beauty, albedo, normal, motion, jx, jy, camera, spec);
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

    static ByteBuffer direct(int floats) { return ByteBuffer.allocateDirect(4 * floats).order(ByteOrder.nativeOrder()); }

    /** The real-time display curve (RenderQueue.writePng) of a top-row-first rgb image; optional left half `left`. */
    static int pixel(float r, float g, float b, float exposure) {
        int p = 0;
        for (float c : new float[]{r, g, b}) {
            float v = Math.max(0, c) * exposure;
            float film = Math.min(1, Math.max(0, (v * (2.51f * v + .03f)) / (v * (2.43f * v + .59f) + .14f)));
            float s = film <= .0031308f ? 12.92f * film : (float)(1.055 * Math.pow(film, 1 / 2.4) - .055);
            p = p << 8 | Math.round(Math.min(1, Math.max(0, s)) * 255);
        }
        return p;
    }
    static void png(Path file, int w, int h, float[] rgb, float exposure) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) { int i = 3 * (y * w + x); img.setRGB(x, y, pixel(rgb[i], rgb[i + 1], rgb[i + 2], exposure)); }
        ImageIO.write(img, "png", file.toFile());
    }

    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        Path dir = Path.of(a[0]), out = Path.of(a[1]);
        float scale = a.length > 2 ? Float.parseFloat(a[2]) : 1f;
        int first = a.length > 3 ? Integer.parseInt(a[3]) : 0;
        int quality = Integer.getInteger("quality", 5);
        float fps = Float.parseFloat(System.getProperty("fps", "24")), clamp = Float.parseFloat(System.getProperty("clamp", "0"));
        float limit = Float.parseFloat(System.getProperty("limit", "64"));
        boolean split = Boolean.getBoolean("split");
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
        Files.createDirectories(out);
        NativeBridge.load();
        ExecutorService writers = Executors.newFixedThreadPool(6);
        List<Future<?>> pending = new ArrayList<>();
        ByteBuffer color = null, diffuse = null, specular = null, normals = null, depth = null, motion = null, output = null;
        int outW = 0, outH = 0;
        long t0 = System.nanoTime();
        double rrSeconds = 0;
        for (int i = 0; i < files.size(); ++i) {
            Frame f = read(files.get(i));
            int w = f.w(), h = f.h(), n = w * h;
            if (color == null) {
                String o = System.getProperty("out");
                if (o != null) { String[] s = o.toLowerCase().split("x"); outW = Integer.parseInt(s[0]); outH = Integer.parseInt(s[1]); }
                else if (quality == 5) { outW = w; outH = h; }
                else throw new IllegalArgumentException("-Dout=WxH is needed for quality " + quality);
                color = direct(4 * n); diffuse = direct(4 * n); specular = direct(4 * n); normals = direct(4 * n);
                depth = direct(n); motion = direct(2 * n); output = direct(4 * outW * outH);
                System.out.printf("RrDenoise: %d frames %dx%d -> %dx%d, mode %d, exposure %.4f (median %.4f, range %.4f..%.4f)%n",
                        files.size(), w, h, outW, outH, quality, exposure, sorted[sorted.length / 2], sorted[0], sorted[sorted.length - 1]);
            }
            int clamped = despeckle(f.beauty(), w, h, clamp);
            float e = f.exposure() > 0 ? f.exposure() : 1f;
            float[] c = f.camera();
            float fx = c[3], fy = c[4], fz = c[5], rx = c[6], ry = c[7], rz = c[8], ux = c[9], uy = c[10], uz = c[11];
            float tanY = c[12], aspect = c[13];
            FloatBuffer col = color.clear().asFloatBuffer(), dif = diffuse.clear().asFloatBuffer(), spe = specular.clear().asFloatBuffer(),
                        nor = normals.clear().asFloatBuffer(), dep = depth.clear().asFloatBuffer(), mot = motion.clear().asFloatBuffer();
            for (int y = 0; y < h; ++y) {                       // NGX row y = renderer row h - 1 - y
                int row = h - 1 - y;
                for (int x = 0; x < w; ++x) {
                    int i3 = 3 * (row * w + x), i4 = 4 * (row * w + x), o = y * w + x;
                    float k = e;
                    float cr = f.beauty()[i3] * k, cg = f.beauty()[i3 + 1] * k, cb = f.beauty()[i3 + 2] * k;
                    if (limit > 0) { cr = Math.min(cr, limit); cg = Math.min(cg, limit); cb = Math.min(cb, limit); }
                    col.put(4 * o, cr).put(4 * o + 1, cg).put(4 * o + 2, cb).put(4 * o + 3, 1f);
                    float sr = f.specRough()[i4], sg = f.specRough()[i4 + 1], sb = f.specRough()[i4 + 2], rough = f.specRough()[i4 + 3];
                    spe.put(4 * o, sr).put(4 * o + 1, sg).put(4 * o + 2, sb).put(4 * o + 3, 1f);
                    dif.put(4 * o, Math.max(0, f.albedo()[i3] - sr)).put(4 * o + 1, Math.max(0, f.albedo()[i3 + 1] - sg))
                       .put(4 * o + 2, Math.max(0, f.albedo()[i3 + 2] - sb)).put(4 * o + 3, 1f);
                    // camera-space normal (x right, y up, z toward the camera: NativeDenoise.cameraSpace) back to world
                    float vx = f.normal()[i3], vy = f.normal()[i3 + 1], vz = f.normal()[i3 + 2];
                    float nx = vx * rx + vy * ux - vz * fx, ny = vx * ry + vy * uy - vz * fy, nz = vx * rz + vy * uz - vz * fz;
                    float len = (float)Math.sqrt(nx * nx + ny * ny + nz * nz);
                    float viewDepth = f.motion()[i4 + 2];
                    if (len < 1e-4f || viewDepth <= 0) {         // the sky: the normal faces the camera (as the real-time pass)
                        float sx = ((x + .5f) / w * 2 - 1) * tanY * aspect, sy = ((row + .5f) / h * 2 - 1) * tanY;
                        nx = -(fx + sx * rx + sy * ux); ny = -(fy + sx * ry + sy * uy); nz = -(fz + sx * rz + sy * uz);
                        len = (float)Math.sqrt(nx * nx + ny * ny + nz * nz);
                        if (len < 1e-4f || viewDepth <= 0) rough = 1f;
                    }
                    nor.put(4 * o, nx / len).put(4 * o + 1, ny / len).put(4 * o + 2, nz / len).put(4 * o + 3, rough);
                    dep.put(o, viewDepth > 0 ? viewDepth : 1e4f);
                    boolean ok = f.motion()[i4 + 3] > 0;
                    // stored: previous position - the sample's offset from the pixel centre (Cinema / offline.cu)
                    mot.put(2 * o, ok ? f.motion()[i4] - (x + .5f) : 0f).put(2 * o + 1, ok ? (row + .5f) - f.motion()[i4 + 1] : 0f);
                }
            }
            long r0 = System.nanoTime();
            NativeBridge.rrDenoise(w, h, outW, outH, quality, color, diffuse, specular, normals, depth, motion,
                                   .5f - f.jx(), f.jy() - .5f, f.camera(), 1000f / fps, e, i == 0, output);
            rrSeconds += (System.nanoTime() - r0) * 1e-9;
            FloatBuffer res = output.asFloatBuffer();
            float[] shown = new float[3 * outW * outH];
            for (int p = 0; p < outW * outH; ++p) for (int ch = 0; ch < 3; ++ch) shown[3 * p + ch] = res.get(4 * p + ch) / e;
            final int ow = outW, oh = outH, idx = first + i;
            final Path target = out.resolve(String.format("frame-%05d.png", idx));
            pending.add(writers.submit(() -> { png(target, ow, oh, shown, exposure); return null; }));
            if (split) {
                final float[] raw = new float[3 * n];
                for (int y = 0; y < h; ++y) System.arraycopy(f.beauty(), 3 * (h - 1 - y) * w, raw, 3 * y * w, 3 * w);
                final Path sp = out.resolve(String.format("split-%05d.png", idx));
                pending.add(writers.submit(() -> {
                    BufferedImage img = new BufferedImage(2 * w, h, BufferedImage.TYPE_INT_RGB);
                    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                        int q = 3 * (y * w + x);
                        img.setRGB(x, y, pixel(raw[q], raw[q + 1], raw[q + 2], exposure));
                        int ox = Math.min(ow - 1, x * ow / w), oy = Math.min(oh - 1, y * oh / h), s3 = 3 * (oy * ow + ox);
                        img.setRGB(w + x, y, pixel(shown[s3], shown[s3 + 1], shown[s3 + 2], exposure));
                    }
                    ImageIO.write(img, "png", sp.toFile());
                    return null;
                }));
            }
            if (i % 24 == 0 || i == files.size() - 1)
                System.out.printf("  frame %d/%d  %.1f s (RR %.0f ms/frame)%s%n", i + 1, files.size(), (System.nanoTime() - t0) * 1e-9,
                                  1000 * rrSeconds / (i + 1), clamp > 0 ? ", " + clamped + " peaks clamped" : "");
        }
        for (Future<?> p : pending) p.get();
        writers.shutdown();
        System.out.printf("RrDenoise done: %d frames in %.1f s -> %s%n", files.size(), (System.nanoTime() - t0) * 1e-9, out);
        NativeBridge.offlineClose(); NativeBridge.close();
    }
}
