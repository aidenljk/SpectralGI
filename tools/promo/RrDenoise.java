import dev.spectralgi.FilmFrame;
import dev.spectralgi.FilmSpace;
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
 *   -Dexr=<dir>     also write the denoised frame as a half-float OpenEXR (ZIP, B/G/R) to <dir>/frame-NNNNN.exr: linear,
 *                   scene radiance x the frame's exposure (the value the display curve takes; for grading), written to a
 *                   temporary name and renamed when complete
 *   -Dpng=false     no display-curve PNGs (EXR only)
 *   -Dfollow=true   frames first .. first+count-1 are denoised as the renderer writes them: waits for each .aov to reach
 *                   its full size (count is required); stops early if a frame does not appear within -Dpatience hours (12)
 * Guides follow the real-time pass (pathtrace.cu writeDlssGuides): rows top first, world normals with roughness in
 * alpha, linear view depth (1e4 for the sky), motion = previous position - jittered sample position (render pixels,
 * y down), jitter handed to NGX as (.5 - jx, jy - .5).
 */
public final class RrDenoise {
    static ByteBuffer direct(int floats) { return ByteBuffer.allocateDirect(Math.multiplyExact(4, floats)).order(ByteOrder.nativeOrder()); }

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
    /** Preserve negative detector responses in the linear master. */
    static short half(float v) {
        return Float.isNaN(v) ? 0 : Float.floatToFloat16(Math.clamp(v, -65504f, 65504f));
    }

    static void putAttr(ByteBuffer b, String name, String type, byte[] value) {
        b.put(name.getBytes()).put((byte)0).put(type.getBytes()).put((byte)0).putInt(value.length).put(value);
    }

    /** Scanline OpenEXR, half B/G/R, ZIP compression (16 lines per chunk), rows top first; exposure as a float attribute. */
    static void exr(Path file, int w, int h, float[] rgb, float scale, float exposure) throws Exception {
        ByteBuffer hdr = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(20000630).putInt(2);
        ByteBuffer ch = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        for (String c : new String[]{"B", "G", "R"}) ch.put(c.getBytes()).put((byte)0).putInt(1).put(new byte[4]).putInt(1).putInt(1);
        ch.put((byte)0);
        putAttr(hdr, "channels", "chlist", Arrays.copyOf(ch.array(), ch.position()));
        putAttr(hdr, "compression", "compression", new byte[]{3});
        byte[] box = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(0).putInt(w - 1).putInt(h - 1).array();
        putAttr(hdr, "dataWindow", "box2i", box);
        putAttr(hdr, "displayWindow", "box2i", box);
        putAttr(hdr, "lineOrder", "lineOrder", new byte[]{0});
        putAttr(hdr, "pixelAspectRatio", "float", ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(1f).array());
        putAttr(hdr, "screenWindowCenter", "v2f", new byte[8]);
        putAttr(hdr, "screenWindowWidth", "float", ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(1f).array());
        putAttr(hdr, "spectralgiExposure", "float", ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(exposure).array());
        hdr.put((byte)0);
        int chunks = (h + 15) / 16;
        byte[][] data = new byte[chunks][];
        java.util.zip.Deflater def = new java.util.zip.Deflater(4);
        for (int c = 0; c < chunks; ++c) {
            int y0 = 16 * c, lines = Math.min(16, h - y0), size = lines * w * 3 * 2;
            byte[] raw = new byte[size];
            int p = 0;
            for (int y = y0; y < y0 + lines; ++y) for (int chn = 2; chn >= 0; --chn) for (int x = 0; x < w; ++x) {
                short s = half(rgb[3 * (y * w + x) + chn] * scale);
                raw[p++] = (byte)s; raw[p++] = (byte)(s >> 8);
            }
            byte[] t = new byte[size];                          // ImfZip: split even / odd bytes, then a byte delta predictor
            int t1 = 0, t2 = (size + 1) / 2;
            for (int i = 0; i < size; ++i) if ((i & 1) == 0) t[t1++] = raw[i]; else t[t2++] = raw[i];
            int prev = t[0] & 255;
            for (int i = 1; i < size; ++i) { int cur = t[i] & 255; t[i] = (byte)(cur - prev + 384); prev = cur; }
            def.reset(); def.setInput(t); def.finish();
            byte[] buf = new byte[size + size / 100 + 64];
            int n = 0;
            while (!def.finished()) { if (n == buf.length) buf = Arrays.copyOf(buf, 2 * buf.length); n += def.deflate(buf, n, buf.length - n); }
            data[c] = n < size ? Arrays.copyOf(buf, n) : raw;
        }
        def.end();
        long offset = hdr.position() + 8L * chunks;
        ByteBuffer table = ByteBuffer.allocate(8 * chunks).order(ByteOrder.LITTLE_ENDIAN);
        for (int c = 0; c < chunks; ++c) { table.putLong(offset); offset += 8 + data[c].length; }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var o = new java.io.BufferedOutputStream(Files.newOutputStream(tmp), 1 << 20)) {
            o.write(hdr.array(), 0, hdr.position());
            o.write(table.array());
            ByteBuffer cb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            for (int c = 0; c < chunks; ++c) {
                o.write(cb.clear().putInt(16 * c).putInt(data[c].length).array());
                o.write(data[c]);
            }
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** CAM1 films are published by rename. Legacy writers may be halfway through a plane. */
    static boolean await(Path p, double hours) throws Exception {
        long deadline = System.currentTimeMillis() + (long)(hours * 3.6e6);
        while (System.currentTimeMillis() < deadline) {
            try {
                if (FilmFrame.completeRr(p)) return true;
            } catch (NoSuchFileException missing) { /* the next film is not ready */ }
            Thread.sleep(1000);
        }
        return false;
    }

    static float[] bottomUp(float[] top, int w, int h) {
        float[] out = new float[top.length];
        for (int y = 0; y < h; ++y) System.arraycopy(top, 3 * (h - 1 - y) * w, out, 3 * y * w, 3 * w);
        return out;
    }

    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        Path dir = Path.of(a[0]), out = Path.of(a[1]);
        float scale = a.length > 2 ? Float.parseFloat(a[2]) : 1f;
        int first = a.length > 3 ? Integer.parseInt(a[3]) : 0;
        int quality = Integer.getInteger("quality", 5);
        float fps = Float.parseFloat(System.getProperty("fps", "24")), clamp = Float.parseFloat(System.getProperty("clamp", "0"));
        float limit = Float.parseFloat(System.getProperty("limit", "64"));
        boolean split = Boolean.getBoolean("split"), follow = Boolean.getBoolean("follow");
        boolean writePng = !"false".equals(System.getProperty("png"));
        Path exrDir = System.getProperty("exr") != null ? Path.of(System.getProperty("exr")) : null;
        double patience = Double.parseDouble(System.getProperty("patience", "12"));
        List<Path> files = new ArrayList<>();
        if (follow) {
            if (a.length < 5) throw new IllegalArgumentException("-Dfollow=true needs [first] [count]");
            for (int f = first; f < first + Integer.parseInt(a[4]); ++f) files.add(dir.resolve(String.format("frame-%05d.aov", f)));
        } else {
            for (int f = first; ; ++f) {
                Path p = dir.resolve(String.format("frame-%05d.aov", f));
                if (!Files.exists(p) || Files.size(p) == 0) break;
                files.add(p);
            }
            if (a.length > 4) files = files.subList(0, Math.min(files.size(), Integer.parseInt(a[4])));
        }
        if (files.isEmpty()) throw new IllegalStateException("no frame-NNNNN.aov in " + dir);
        if (follow && !await(files.get(0), patience)) throw new IllegalStateException(files.get(0) + " did not appear");
        float exposure;
        float[] sorted;
        if (follow) { exposure = FilmFrame.exposureOf(files.get(0)) * scale; sorted = new float[]{exposure / scale}; }
        else {
            float[] ex = new float[files.size()];
            for (int i = 0; i < ex.length; ++i) ex[i] = FilmFrame.exposureOf(files.get(i));
            sorted = ex.clone(); Arrays.sort(sorted);
            exposure = sorted[sorted.length / 2] * scale;
        }
        Files.createDirectories(out);
        if (exrDir != null) Files.createDirectories(exrDir);
        NativeBridge.loadOffline();
        try (var writers = Executors.newFixedThreadPool(3)) {
            FilmSpace previousSpace = null;
            final boolean look = Boolean.getBoolean("look");
            List<Future<?>> pending = new ArrayList<>();
            ByteBuffer color = null, diffuse = null, specular = null, normals = null, depth = null, motion = null, output = null;
            int outW = 0, outH = 0, inW = 0, inH = 0;
            long t0 = System.nanoTime();
            double rrSeconds = 0;
            for (int i = 0; i < files.size(); ++i) {
                if (follow && i > 0 && !await(files.get(i), patience)) {
                    System.out.printf("RrDenoise: %s did not appear, stopping after %d frames%n", files.get(i), i);
                    break;
                }
                FilmFrame f;
                try { f = FilmFrame.read(files.get(i)); }
                catch (NoSuchFileException gone) { System.out.printf("RrDenoise: %s removed, stopping%n", gone.getFile()); break; }
                if (!f.jittered()) throw new IllegalStateException(files.get(i) +
                        " has no RR data (render with -Dspectralgi.cinemaRr=1 -Dspectralgi.cinemaAov=true)");
                FilmSpace space = FilmSpace.spectral(f.camera());
                int w = f.w(), h = f.h(), n = w * h;
                if (color == null) {
                    inW = w; inH = h;
                    String o = System.getProperty("out");
                    if (o != null) { String[] s = o.toLowerCase().split("x"); outW = Integer.parseInt(s[0]); outH = Integer.parseInt(s[1]); }
                    else if (quality == 5) { outW = w; outH = h; }
                    else throw new IllegalArgumentException("-Dout=WxH is needed for quality " + quality);
                    color = direct(4 * n); diffuse = direct(4 * n); specular = direct(4 * n); normals = direct(4 * n);
                    depth = direct(n); motion = direct(2 * n); output = direct(Math.multiplyExact(4, Math.multiplyExact(outW, outH)));
                    System.out.printf("RrDenoise: %d frames %dx%d -> %dx%d, mode %d, exposure %.4f (median %.4f, range %.4f..%.4f)%n",
                            files.size(), w, h, outW, outH, quality, exposure, sorted[sorted.length / 2], sorted[0], sorted[sorted.length - 1]);
                }
                if (w != inW || h != inH) throw new IllegalArgumentException("Changed RR input dimensions");
                int clamped = f.despeckle(clamp);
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
                space.encode(color, 4);
                space.encode(diffuse, 4);
                space.encode(specular, 4);
                long r0 = System.nanoTime();
                NativeBridge.rrDenoise(w, h, outW, outH, quality, color, diffuse, specular, normals, depth, motion,
                                       .5f - f.jx(), f.jy() - .5f, f.camera(), 1000f / fps, e, space != previousSpace, output);
                previousSpace = space;
                rrSeconds += (System.nanoTime() - r0) * 1e-9;
                space.decode(output, 4);
                FloatBuffer res = output.asFloatBuffer();
                float[] shown = new float[3 * outW * outH];
                for (int p = 0; p < outW * outH; ++p) for (int ch = 0; ch < 3; ++ch) shown[3 * p + ch] = res.get(4 * p + ch) / e;
                final int ow = outW, oh = outH, idx = first + i;
                final Path target = out.resolve(String.format("frame-%05d.png", idx));
                final float fe = e;
                float[] clean = bottomUp(shown, ow, oh);
                float[] composite = f.compositeWeather(files.get(i), clean, ow, oh);
                float[] display = writePng || split ? f.develop(files.get(i), composite, ow, oh, exposure, look) : null;
                if (writePng) pending.add(writers.submit(() -> { FilmFrame.writePng(target, ow, oh, display); return null; }));
                if (exrDir != null) {
                    final Path ex = exrDir.resolve(String.format("frame-%05d.exr", idx));
                    float[] master = composite == clean ? shown : bottomUp(composite, ow, oh);
                    pending.add(writers.submit(() -> { exr(ex, ow, oh, master, fe, fe); return null; }));
                }
                if (split) {
                    float[] noisy = f.compositeWeather(files.get(i), f.beauty(), w, h);
                    final float[] raw = f.develop(files.get(i), noisy, w, h, exposure, look);
                    final Path sp = out.resolve(String.format("split-%05d.png", idx));
                    pending.add(writers.submit(() -> {
                        BufferedImage img = new BufferedImage(2 * w, h, BufferedImage.TYPE_INT_RGB);
                        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                            int q = 3 * ((h - 1 - y) * w + x);
                            img.setRGB(x, y, pixel(raw[q], raw[q + 1], raw[q + 2], 1f));
                            int ox = Math.min(ow - 1, x * ow / w), oy = Math.min(oh - 1, y * oh / h), s3 = 3 * ((oh - 1 - oy) * ow + ox);
                            img.setRGB(w + x, y, pixel(display[s3], display[s3 + 1], display[s3 + 2], 1f));
                        }
                        ImageIO.write(img, "png", sp.toFile());
                        return null;
                    }));
                }
                if (follow || pending.size() >= 3) {
                    for (Future<?> p : pending) p.get();
                    pending.clear();
                }
                if (i % 24 == 0 || i == files.size() - 1)
                    System.out.printf("  frame %d/%d  %.1f s (RR %.0f ms/frame)%s%n", i + 1, files.size(), (System.nanoTime() - t0) * 1e-9,
                                      1000 * rrSeconds / (i + 1), clamp > 0 ? ", " + clamped + " peaks clamped" : "");
            }
            for (Future<?> p : pending) p.get();
            System.out.printf("RrDenoise done: %d frames in %.1f s -> %s%n", files.size(), (System.nanoTime() - t0) * 1e-9, out);
        } finally {
            NativeBridge.offlineClose();
        }
    }
}
