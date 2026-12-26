import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;

/**
 * Grading of the showcase EXR frames (RrDenoise -Dexr: half B/G/R, ZIP or uncompressed scanlines, linear radiance x the
 * shot's exposure) through the renderer's display curve (RenderQueue.writePng: ACES fit, sRGB), CPU only.
 * java Grade.java <exr dir> [first] [count]       -> rgb48le frames on stdout (for ffmpeg -f rawvideo -pix_fmt rgb48le)
 * java -Dpng=<file> Grade.java <exr dir> <frame>  -> one graded frame as an 8-bit PNG (grade check)
 * -Dgrade="exposure=0.3,wb=1.04:1:0.95,sat=1.1,contrast=1.08,lift=0.01,vignette=0.15"
 *   exposure  stops on the linear value; wb  red:green:blue gains (linear); contrast  power around mid grey (0.18) in
 *   the linear domain; sat  saturation (Rec.709 luma kept); lift  display-space black level; vignette  edge darkening
 *   (cos^4-like falloff strength, 0 = off). Missing frames stop the sequence.
 */
public final class Grade {
    record Img(int w, int h, float[] rgb) {}

    static Img read(Path file) throws IOException {
        byte[] d = Files.readAllBytes(file);
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt() != 20000630) throw new IOException(file + ": not OpenEXR");
        b.getInt();
        int w = 0, h = 0, compression = 0; List<String> channels = new ArrayList<>();
        while (true) {
            String name = cstr(b); if (name.isEmpty()) break;
            String type = cstr(b); int size = b.getInt(); int end = b.position() + size;
            switch (name) {
                case "dataWindow" -> { int x0 = b.getInt(), y0 = b.getInt(), x1 = b.getInt(), y1 = b.getInt(); w = x1 - x0 + 1; h = y1 - y0 + 1; }
                case "compression" -> compression = b.get();
                case "channels" -> {
                    while (true) {
                        String c = cstr(b); if (c.isEmpty()) break;
                        if (b.getInt() != 1) throw new IOException(file + ": channel " + c + " is not half");
                        b.position(b.position() + 12); channels.add(c);
                    }
                }
                default -> { }
            }
            b.position(end);
        }
        if (compression != 0 && compression != 3) throw new IOException(file + ": compression " + compression + " (ZIP or none only)");
        int per = compression == 3 ? 16 : 1, chunks = (h + per - 1) / per;
        long[] offsets = new long[chunks];
        for (int c = 0; c < chunks; ++c) offsets[c] = b.getLong();
        float[] rgb = new float[3 * w * h];
        int nc = channels.size();
        int[] target = new int[nc];
        for (int c = 0; c < nc; ++c) target[c] = switch (channels.get(c)) { case "R" -> 0; case "G" -> 1; case "B" -> 2; default -> -1; };
        Inflater inf = new Inflater();
        for (int c = 0; c < chunks; ++c) {
            b.position((int)offsets[c]);
            int y0 = b.getInt(), size = b.getInt(), lines = Math.min(per, h - y0), full = lines * w * nc * 2;
            byte[] raw;
            if (size < full) {
                byte[] t = new byte[full];
                inf.reset(); inf.setInput(d, b.position(), size);
                try { int n = 0; while (n < full) { int k = inf.inflate(t, n, full - n); if (k == 0 && (inf.finished() || inf.needsInput())) break; n += k; } }
                catch (java.util.zip.DataFormatException e) { throw new IOException(file + ": " + e.getMessage()); }
                for (int i = 1; i < full; ++i) t[i] = (byte)(t[i - 1] + t[i] - 128);
                raw = new byte[full];
                int half = (full + 1) / 2;
                for (int i = 0; i < full; ++i) raw[i] = (i & 1) == 0 ? t[i >> 1] : t[half + (i >> 1)];
            } else { raw = Arrays.copyOfRange(d, b.position(), b.position() + full); }
            int p = 0;
            for (int l = 0; l < lines; ++l) for (int ch = 0; ch < nc; ++ch) for (int x = 0; x < w; ++x, p += 2) {
                if (target[ch] < 0) continue;
                short s = (short)((raw[p] & 255) | raw[p + 1] << 8);
                rgb[3 * ((y0 + l) * w + x) + target[ch]] = Float.float16ToFloat(s);
            }
        }
        inf.end();
        return new Img(w, h, rgb);
    }

    static String cstr(ByteBuffer b) { StringBuilder s = new StringBuilder(); byte c; while ((c = b.get()) != 0) s.append((char)c); return s.toString(); }

    static final class Params {
        double exposure = 0, sat = 1, contrast = 1, lift = 0, vignette = 0; double[] wb = {1, 1, 1};
        static Params parse(String spec) {
            Params p = new Params();
            if (spec == null || spec.isBlank()) return p;
            for (String kv : spec.split(",")) {
                String[] t = kv.trim().split("=");
                switch (t[0]) {
                    case "exposure" -> p.exposure = Double.parseDouble(t[1]);
                    case "sat" -> p.sat = Double.parseDouble(t[1]);
                    case "contrast" -> p.contrast = Double.parseDouble(t[1]);
                    case "lift" -> p.lift = Double.parseDouble(t[1]);
                    case "vignette" -> p.vignette = Double.parseDouble(t[1]);
                    case "wb" -> { String[] g = t[1].split(":"); for (int i = 0; i < 3; ++i) p.wb[i] = Double.parseDouble(g[i]); }
                    default -> throw new IllegalArgumentException("unknown grade parameter " + t[0]);
                }
            }
            return p;
        }
    }

    /** Graded display values 0..1 (sRGB encoded) of one image. */
    static float[] grade(Img img, Params p) {
        int w = img.w(), h = img.h();
        float[] out = new float[3 * w * h];
        double gain = Math.pow(2, p.exposure);
        for (int y = 0; y < h; ++y) {
            double vy = (y + .5) / h * 2 - 1;
            for (int x = 0; x < w; ++x) {
                int i = 3 * (y * w + x);
                double vx = ((x + .5) / w * 2 - 1) * w / (double)h;
                double vig = p.vignette > 0 ? Math.pow(1 / (1 + p.vignette * .25 * (vx * vx + vy * vy)), 2) : 1;
                double r = Math.max(0, img.rgb()[i]) * gain * p.wb[0] * vig, g = Math.max(0, img.rgb()[i + 1]) * gain * p.wb[1] * vig,
                       bl = Math.max(0, img.rgb()[i + 2]) * gain * p.wb[2] * vig;
                if (p.contrast != 1) { r = .18 * Math.pow(r / .18, p.contrast); g = .18 * Math.pow(g / .18, p.contrast); bl = .18 * Math.pow(bl / .18, p.contrast); }
                if (p.sat != 1) {
                    double l = .2126 * r + .7152 * g + .0722 * bl;
                    r = Math.max(0, l + (r - l) * p.sat); g = Math.max(0, l + (g - l) * p.sat); bl = Math.max(0, l + (bl - l) * p.sat);
                }
                out[i] = display(r, p.lift); out[i + 1] = display(g, p.lift); out[i + 2] = display(bl, p.lift);
            }
        }
        return out;
    }

    /** RenderQueue.writePng's curve (ACES fit, then sRGB), then a display-space lift. */
    static float display(double v, double lift) {
        double film = Math.min(1, Math.max(0, (v * (2.51 * v + .03)) / (v * (2.43 * v + .59) + .14)));
        double s = film <= .0031308 ? 12.92 * film : 1.055 * Math.pow(film, 1 / 2.4) - .055;
        return (float)(lift + (1 - lift) * Math.min(1, Math.max(0, s)));
    }

    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        Path dir = Path.of(a[0]);
        Params p = Params.parse(System.getProperty("grade"));
        String png = System.getProperty("png");
        if (png != null) {
            int f = Integer.parseInt(a[1]);
            Img img = read(dir.resolve(String.format("frame-%05d.exr", f)));
            float[] g = grade(img, p);
            BufferedImage bi = new BufferedImage(img.w(), img.h(), BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < img.h(); ++y) for (int x = 0; x < img.w(); ++x) {
                int i = 3 * (y * img.w() + x);
                bi.setRGB(x, y, Math.round(g[i] * 255) << 16 | Math.round(g[i + 1] * 255) << 8 | Math.round(g[i + 2] * 255));
            }
            ImageIO.write(bi, "png", new File(png));
            return;
        }
        int first = a.length > 1 ? Integer.parseInt(a[1]) : 0, count = a.length > 2 ? Integer.parseInt(a[2]) : Integer.MAX_VALUE;
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(2, Runtime.getRuntime().availableProcessors() - 2));
        Deque<Future<byte[]>> queue = new ArrayDeque<>();
        OutputStream out = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 22);
        int next = first, written = 0;
        while (true) {
            while (queue.size() < 12 && next - first < count) {
                Path f = dir.resolve(String.format("frame-%05d.exr", next));
                if (!Files.exists(f)) { count = next - first; break; }
                queue.add(pool.submit(() -> {
                    Img img = read(f);
                    float[] g = grade(img, p);
                    byte[] o = new byte[g.length * 2];
                    for (int i = 0; i < g.length; ++i) { int v = Math.round(g[i] * 65535); o[2 * i] = (byte)v; o[2 * i + 1] = (byte)(v >> 8); }
                    return o;
                }));
                ++next;
            }
            if (queue.isEmpty()) break;
            out.write(queue.poll().get());
            ++written;
        }
        out.flush();
        pool.shutdown();
        System.err.printf("Grade: %d frames from %s%n", written, dir);
    }
}
