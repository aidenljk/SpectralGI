import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.font.FontRenderContext;
import java.awt.font.GlyphVector;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;
import javax.imageio.ImageIO;

/**
 * The promo's picture: composites the graded clips (grade-promo.py) with the motion design, 60 s at 24 fps, 120 BPM
 * (one beat = 12 frames, one bar = 48; Music.java is the matching soundtrack). All compositing is in linear light.
 * <pre>
 *   0- 144  intro: a line of light draws, the theme line types in above it
 * 144- 192  the line opens like a slit onto the cathedral
 * 312- 336  soft diagonal wipe with a hairline of light into sakura-stream; the camera surfaces at 432 (18 s)
 * 516- 540  defocus dissolve into harbor-glide (day to night)
 * 696- 720  light-first dissolve into harbor-village (the bright windows arrive first)
 * 852- 882  a slow fade to black, the line returns and opens onto the grotto (the drop, 36 s)
 *1074-1200  the last grotto frames break into light particles that swirl into the wordmark
 *1200       the wordmark locks (impact), shockwave, glint, tagline; fade out from 1392
 * </pre>
 * java -Xmx12g Promo.java <clip dir> <out dir> <ffmpeg> [-Dscale=0.5] [-Dpng=f,f,...] [-Dlangs=zh,en] [-Dfrom= -Dto=]
 * png mode writes <out dir>/<lang>-<frame>.png; otherwise <out dir>/master-<lang>.mov (ProRes 422 HQ, BT.709).
 */
public class Promo {
    static int W, H;
    static float S;                      // pixel scale: 1 at 1440p
    static final int TOTAL = 1440;
    static final int LINE0 = 10, CATH0 = 144, OPEN1 = 192, SAK0 = 324, SAK_SRC = 20, WIPE0 = 312, WIPE1 = 336, SURFACE = 432,
        DEF0 = 516, HARB0 = 528, DEF1 = 540, VILL0 = 696, DISS1 = 720, PUSH0 = 852, GROT0 = 864, SLIT1 = 882,
        LAVA = 1056, EMIT0 = 1074, EMIT1 = 1112, LOCK = 1200, FADE0 = 1392;
    static String FF;
    static Path CLIPS;
    static final float[] DEC = new float[65536];
    static final int ENC_N = 1 << 16;
    static final int[] ENC = new int[ENC_N + 1];

    // ================================================================ utilities
    static float clamp01(double x) { return (float) Math.max(0, Math.min(1, x)); }
    static float smooth(double e0, double e1, double x) { float t = clamp01((x - e0) / (e1 - e0)); return t * t * (3 - 2 * t); }
    static float easeOut(double x) { double t = clamp01(x); return (float) (1 - Math.pow(1 - t, 3)); }
    static float easeIn(double x) { double t = clamp01(x); return (float) (t * t * t); }
    static float easeInOut(double x) { double t = clamp01(x); return (float) (t < .5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2); }
    static float gauss(double x) { return (float) Math.exp(-x * x); }
    static float[] frame() { return new float[W * H * 3]; }
    static void rows(java.util.function.IntConsumer body) { IntStream.range(0, H).parallel().forEach(body); }
    static double srgbEotf(double v) { return v <= .04045 ? v / 12.92 : Math.pow((v + .055) / 1.055, 2.4); }
    static double srgbOetf(double v) { return v <= .0031308 ? v * 12.92 : 1.055 * Math.pow(v, 1 / 2.4) - .055; }
    static {
        for (int i = 0; i < 65536; i++) DEC[i] = (float) srgbEotf(i / 65535.0);
        for (int i = 0; i <= ENC_N; i++) { double s = (double) i / ENC_N; ENC[i] = (int) Math.round(srgbOetf(s * s) * 65535); }
    }
    static int enc16(float lin) {
        if (!(lin > 0)) return 0;
        if (lin >= 1) return 65535;
        return ENC[(int) (Math.sqrt(lin) * ENC_N + .5)];
    }
    static double hash(int a, int b) {
        long h = a * 0x9E3779B97F4A7C15L + b * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 31; h *= 0xBF58476D1CE4E5B9L; h ^= h >>> 29;
        return (h >>> 11) * 0x1.0p-53;
    }
    static double vnoise(double x, double y) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        double fx = x - ix, fy = y - iy;
        fx = fx * fx * (3 - 2 * fx); fy = fy * fy * (3 - 2 * fy);
        double a = hash(ix, iy), b = hash(ix + 1, iy), c = hash(ix, iy + 1), d = hash(ix + 1, iy + 1);
        return a + (b - a) * fx + (c - a) * fy + (a - b - c + d) * fx * fy;
    }
    /** a visible-spectrum colour, t = 0 red .. 1 violet, linear sRGB scaled to max 1 (CIE fit of Wyman et al. 2013) */
    static float[] spectral(double t) {
        double l = 680 - 270 * clamp01(t);
        double x = 1.056 * g(l, 599.8, 37.9, 31.0) + .362 * g(l, 442.0, 16.0, 26.7) - .065 * g(l, 501.1, 20.4, 26.2);
        double y = .821 * g(l, 568.8, 46.9, 40.5) + .286 * g(l, 530.9, 16.3, 31.1);
        double z = 1.217 * g(l, 437.0, 11.8, 36.0) + .681 * g(l, 459.0, 26.0, 13.8);
        double r = 3.2406 * x - 1.5372 * y - .4986 * z, gg = -.9689 * x + 1.8758 * y + .0415 * z, b = .0557 * x - .2040 * y + 1.0570 * z;
        r = Math.max(0, r); gg = Math.max(0, gg); b = Math.max(0, b);
        double m = Math.max(r, Math.max(gg, b));
        // lift towards white a little: pure spectral primaries look harsh on screen
        return new float[]{(float) (.85 * r / m + .15), (float) (.85 * gg / m + .15), (float) (.85 * b / m + .15)};
    }
    static double g(double l, double mu, double s1, double s2) { double t = (l - mu) / (l < mu ? s1 : s2); return Math.exp(-.5 * t * t); }

    static float sample(float[] img, double x, double y, int c) {
        x = Math.max(0, Math.min(W - 1.001, x)); y = Math.max(0, Math.min(H - 1.001, y));
        int x0 = (int) x, y0 = (int) y; float fx = (float) (x - x0), fy = (float) (y - y0);
        int i = (y0 * W + x0) * 3 + c;
        float a = img[i], b = img[i + 3], d = img[i + W * 3], e = img[i + W * 3 + 3];
        return (a + (b - a) * fx) * (1 - fy) + (d + (e - d) * fx) * fy;
    }
    /** zoom about the centre with radial blur, chromatic aberration (ca: relative scale between R and B) and gain */
    static float[] lens(float[] src, double scale, double blur, double ca, double gain) {
        float[] out = frame();
        double cx = W / 2.0, cy = H / 2.0;
        int taps = blur > 0 ? Math.max(2, (int) Math.ceil(blur * 120)) : 1;
        rows(y -> {
            for (int x = 0; x < W; x++) {
                double dx = (x - cx) / scale, dy = (y - cy) / scale;
                int o = (y * W + x) * 3;
                for (int c = 0; c < 3; c++) {
                    double k = c == 0 ? 1 - ca : c == 2 ? 1 + ca : 1, acc = 0;
                    for (int t = 0; t < taps; t++) {
                        double s = k * (1 - blur * t / Math.max(1, taps - 1));
                        acc += sample(src, cx + dx * s, cy + dy * s, c);
                    }
                    out[o + c] = (float) (acc / taps * gain);
                }
            }
        });
        return out;
    }

    // ================================================================ blur and bloom (quarter resolution)
    static void boxBlur(float[] p, int w, int h, int r) {
        if (r < 1) return;
        float[] tmp = new float[p.length];
        for (int pass = 0; pass < 3; pass++) {
            IntStream.range(0, h).parallel().forEach(y -> {
                int row = y * w; float acc = 0;
                for (int x = -r; x <= r; x++) acc += p[row + Math.max(0, Math.min(w - 1, x))];
                for (int x = 0; x < w; x++) {
                    tmp[row + x] = acc / (2 * r + 1);
                    acc += p[row + Math.min(w - 1, x + r + 1)] - p[row + Math.max(0, x - r)];
                }
            });
            IntStream.range(0, w).parallel().forEach(x -> {
                float acc = 0;
                for (int y = -r; y <= r; y++) acc += tmp[Math.max(0, Math.min(h - 1, y)) * w + x];
                for (int y = 0; y < h; y++) {
                    p[y * w + x] = acc / (2 * r + 1);
                    acc += tmp[Math.min(h - 1, y + r + 1) * w + x] - tmp[Math.max(0, y - r) * w + x];
                }
            });
        }
    }
    /** adds a two-radius glow of img (above threshold) to dst: quarter resolution, bilinear upsample */
    static void bloom(float[] img, float[] dst, float threshold, float k1, float k2) {
        int w = W / 4, h = H / 4;
        float[][] small = new float[3][w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++)
                for (int c = 0; c < 3; c++) {
                    float acc = 0;
                    for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) acc += img[((y * 4 + j) * W + x * 4 + i) * 3 + c];
                    small[c][y * w + x] = Math.max(0, acc / 16 - threshold);
                }
        });
        float[][] wide = new float[3][];
        for (int c = 0; c < 3; c++) {
            wide[c] = small[c].clone();
            boxBlur(small[c], w, h, Math.max(1, Math.round(3 * S)));
            boxBlur(wide[c], w, h, Math.max(2, Math.round(14 * S)));
        }
        rows(y -> {
            double sy = Math.min(h - 1.001, Math.max(0, (y + .5) / 4 - .5));
            int y0 = (int) sy; float fy = (float) (sy - y0);
            for (int x = 0; x < W; x++) {
                double sx = Math.min(w - 1.001, Math.max(0, (x + .5) / 4 - .5));
                int x0 = (int) sx; float fx = (float) (sx - x0);
                int i = y0 * w + x0;
                for (int c = 0; c < 3; c++) {
                    float[] a = small[c], b = wide[c];
                    float va = (a[i] * (1 - fx) + a[i + 1] * fx) * (1 - fy) + (a[i + w] * (1 - fx) + a[i + w + 1] * fx) * fy;
                    float vb = (b[i] * (1 - fx) + b[i + 1] * fx) * (1 - fy) + (b[i + w] * (1 - fx) + b[i + w + 1] * fx) * fy;
                    dst[(y * W + x) * 3 + c] += k1 * va + k2 * vb;
                }
            }
        });
    }

    // ================================================================ clips
    static final class Clip {
        final String name; final int frames; Process p; InputStream in; int next = -1, cachedIdx = -1; float[] cached;
        final byte[] raw;
        Clip(String name, int frames) { this.name = name; this.frames = frames; raw = new byte[W * H * 6]; }
        float[] get(int k) {
            k = Math.max(0, Math.min(frames - 1, k));
            if (k == cachedIdx) return cached;
            try {
                if (p == null || k < next || k > next + 24) restart(k);
                while (next < k) { readFully(); next++; }
                readFully(); next++;
            } catch (IOException e) { throw new RuntimeException(name + " frame " + k, e); }
            float[] f = frame();
            rows(y -> {
                for (int i = y * W * 3, e = i + W * 3; i < e; i++) f[i] = DEC[(raw[2 * i] & 255) | (raw[2 * i + 1] & 255) << 8];
            });
            cachedIdx = k; cached = f;
            return f;
        }
        void readFully() throws IOException {
            int o = 0;
            while (o < raw.length) { int n = in.read(raw, o, raw.length - o); if (n < 0) throw new IOException("EOF"); o += n; }
        }
        void restart(int k) throws IOException {
            close();
            ProcessBuilder pb = new ProcessBuilder(FF, "-v", "error", "-ss", String.format(Locale.ROOT, "%.6f", Math.max(0, (k - .25) / 24)),
                "-i", CLIPS.resolve(name + ".mov").toString(), "-vf",
                "scale=" + W + ":" + H + ":flags=lanczos:in_color_matrix=bt709:in_range=tv,format=rgb48le", "-f", "rawvideo", "-");
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            p = pb.start(); in = new BufferedInputStream(p.getInputStream(), 1 << 22); next = k;
        }
        void close() { if (p != null) { p.destroy(); p = null; } }
    }
    static Clip cath, sak, harb, vill, grot;

    // ================================================================ text
    static final class Mask {
        final int w, h; final float[] a; final float ox, oy;   // mask pixel (0,0) sits at pen + (ox, oy)
        Mask(int w, int h, float[] a, float ox, float oy) { this.w = w; this.h = h; this.a = a; this.ox = ox; this.oy = oy; }
        Mask blurred(int r) {
            int p = r * 3;
            float[] b = new float[(w + 2 * p) * (h + 2 * p)];
            for (int y = 0; y < h; y++) System.arraycopy(a, y * w, b, (y + p) * (w + 2 * p) + p, w);
            boxBlur(b, w + 2 * p, h + 2 * p, r);
            return new Mask(w + 2 * p, h + 2 * p, b, ox - p, oy - p);
        }
    }
    static final class Line {
        Mask[] glyph; float[] pen; float width; Mask whole, glow, soft, shadow; float top, bottom;
    }
    static final Map<String, Line> TEXT = new HashMap<>();
    static Line text(String s, String family, double size, double tracking) {
        return TEXT.computeIfAbsent(s + "|" + family + "|" + size + "|" + tracking, k -> layout(s, family, size, tracking));
    }
    static Line layout(String s, String family, double size, double tracking) {
        Font font = new Font(family, Font.PLAIN, 10).deriveFont((float) size);
        FontRenderContext frc = new FontRenderContext(new AffineTransform(), true, true);
        GlyphVector gv = font.createGlyphVector(frc, s);
        int n = gv.getNumGlyphs();
        Line l = new Line();
        l.glyph = new Mask[n]; l.pen = new float[n];
        List<Shape> shapes = new ArrayList<>();
        double extra = tracking * size;
        for (int i = 0; i < n; i++) {
            double px = gv.getGlyphPosition(i).getX() + i * extra;
            l.pen[i] = (float) px;
            Shape sh = gv.getGlyphOutline(i);
            sh = AffineTransform.getTranslateInstance(i * extra, 0).createTransformedShape(sh);
            shapes.add(sh);
            l.glyph[i] = raster(List.of(sh), px);
        }
        l.width = (float) (gv.getGlyphPosition(n).getX() + (n - 1) * extra);
        l.whole = raster(shapes, 0);
        l.top = l.whole.oy; l.bottom = l.whole.oy + l.whole.h;
        l.glow = l.whole.blurred(Math.max(1, Math.round((float) size * .06f)));
        l.soft = l.whole.blurred(Math.max(1, Math.round((float) size * .015f)));
        l.shadow = l.whole.blurred(Math.max(2, Math.round((float) size * .12f)));
        return l;
    }
    /** rasterise outlines; the mask origin is relative to pen x = penX (glyph masks) or 0 (whole line) */
    static Mask raster(List<Shape> shapes, double penX) {
        Rectangle2D b = null;
        for (Shape sh : shapes) { Rectangle2D r = sh.getBounds2D(); b = b == null ? r : b.createUnion(r); }
        if (b == null || b.isEmpty()) return new Mask(1, 1, new float[1], 0, 0);
        int x0 = (int) Math.floor(b.getMinX()) - 2, y0 = (int) Math.floor(b.getMinY()) - 2;
        int w = (int) Math.ceil(b.getMaxX()) + 2 - x0, h = (int) Math.ceil(b.getMaxY()) + 2 - y0;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.translate(-x0, -y0);
        g.setColor(java.awt.Color.WHITE);
        for (Shape sh : shapes) g.fill(sh);
        g.dispose();
        byte[] px = ((DataBufferByte) img.getRaster().getDataBuffer()).getData();
        float[] a = new float[w * h];
        for (int i = 0; i < a.length; i++) a[i] = (px[i] & 255) / 255f;
        return new Mask(w, h, a, (float) (x0 - penX), y0);
    }
    interface Shade { float at(int x, int y); }
    static final int SCREEN = 0, DARKEN = 1, LIGHT = 2;
    /**
     * stamps a mask at pen (x, y). SCREEN: out = 1-(1-out)(1-c*a); DARKEN: out *= 1-c[0]*a; LIGHT: out += c*a (hdr).
     * shade: optional per-pixel multiplier (reveal wipes); colour may be a per-pixel function through tint.
     */
    static void stamp(float[] out, Mask m, double x, double y, float[] c, float alpha, int mode, Shade shade, Tint tint) {
        if (alpha <= 0) return;
        double mx = x + m.ox, my = y + m.oy;
        int X0 = Math.max(0, (int) Math.floor(mx)), Y0 = Math.max(0, (int) Math.floor(my));
        int X1 = Math.min(W - 1, (int) Math.ceil(mx + m.w)), Y1 = Math.min(H - 1, (int) Math.ceil(my + m.h));
        if (X0 > X1 || Y0 > Y1) return;
        IntStream.rangeClosed(Y0, Y1).parallel().forEach(Y -> {
            double sy = Y - my;
            int iy = (int) Math.floor(sy); float fy = (float) (sy - iy);
            float[] col = new float[3];
            for (int X = X0; X <= X1; X++) {
                double sx = X - mx;
                int ix = (int) Math.floor(sx); float fx = (float) (sx - ix);
                float a = (at(m, ix, iy) * (1 - fx) + at(m, ix + 1, iy) * fx) * (1 - fy)
                    + (at(m, ix, iy + 1) * (1 - fx) + at(m, ix + 1, iy + 1) * fx) * fy;
                if (a <= 0) continue;
                a *= alpha;
                if (shade != null) { a *= shade.at(X, Y); if (a <= 0) continue; }
                int o = (Y * W + X) * 3;
                if (tint != null) tint.at(X, Y, col); else { col[0] = c[0]; col[1] = c[1]; col[2] = c[2]; }
                for (int k = 0; k < 3; k++) {
                    if (mode == SCREEN) out[o + k] = 1 - (1 - out[o + k]) * (1 - Math.min(1, col[k] * a));
                    else if (mode == DARKEN) out[o + k] *= 1 - Math.min(1, col[0] * a);
                    else out[o + k] += col[k] * a;
                }
            }
        });
    }
    interface Tint { void at(int x, int y, float[] c); }
    static float at(Mask m, int x, int y) { return x < 0 || y < 0 || x >= m.w || y >= m.h ? 0 : m.a[y * m.w + x]; }

    // ================================================================ light primitives
    /** horizontal line of light: white core, glow, chromatic split (R above, B below), optional rainbow along x */
    static void hline(float[] L, double cx, double cy, double half, double intensity, double core, double glow, boolean rainbow) {
        if (intensity <= 0 || half <= 0) return;
        int reach = (int) Math.ceil(glow * 9 + 4);
        int y0 = Math.max(0, (int) (cy - reach)), y1 = Math.min(H - 1, (int) (cy + reach));
        double split = 1.6 * S;
        IntStream.rangeClosed(y0, y1).parallel().forEach(y -> {
            for (int x = 0; x < W; x++) {
                double ax = Math.abs(x - cx), along;
                if (ax <= half * .8) along = 1;
                else if (ax <= half) along = 1 - smooth(half * .8, half, ax) * .85;
                else along = .15 * Math.exp(-(ax - half) / (40 * S));
                if (along < 1e-3) continue;
                float[] rb = rainbow ? spectral((x - (cx - half)) / (2 * half)) : null;
                int o = (y * W + x) * 3;
                for (int c = 0; c < 3; c++) {
                    double dy = Math.abs(y - cy + (c == 0 ? split : c == 2 ? -split : 0));
                    double v = Math.exp(-(dy / core) * (dy / core)) + .3 * Math.exp(-dy / glow) + .06 * Math.exp(-dy / (glow * 5));
                    double tintc = rainbow ? .35 + .65 * rb[c] : 1;
                    L[o + c] += (float) (v * along * intensity * tintc);
                }
            }
        });
    }
    static void blob(float[] L, double x, double y, double sigma, float[] c, double intensity) {
        int r = (int) Math.ceil(sigma * 3);
        for (int j = -r; j <= r; j++) {
            int Y = (int) Math.round(y) + j;
            if (Y < 0 || Y >= H) continue;
            for (int i = -r; i <= r; i++) {
                int X = (int) Math.round(x) + i;
                if (X < 0 || X >= W) continue;
                double dx = X - x, dy = Y - y;
                double v = intensity * Math.exp(-(dx * dx + dy * dy) / (2 * sigma * sigma));
                int o = (Y * W + X) * 3;
                L[o] += (float) (v * c[0]); L[o + 1] += (float) (v * c[1]); L[o + 2] += (float) (v * c[2]);
            }
        }
    }
    static void splat(float[] L, double x, double y, float r, float g, float b) {
        if (x < 0 || y < 0 || x >= W - 1 || y >= H - 1) return;
        int x0 = (int) x, y0 = (int) y; float fx = (float) (x - x0), fy = (float) (y - y0);
        int o = (y0 * W + x0) * 3;
        float w00 = (1 - fx) * (1 - fy), w10 = fx * (1 - fy), w01 = (1 - fx) * fy, w11 = fx * fy;
        L[o] += r * w00; L[o + 1] += g * w00; L[o + 2] += b * w00;
        L[o + 3] += r * w10; L[o + 4] += g * w10; L[o + 5] += b * w10;
        int o2 = o + W * 3;
        L[o2] += r * w01; L[o2 + 1] += g * w01; L[o2 + 2] += b * w01;
        L[o2 + 3] += r * w11; L[o2 + 4] += g * w11; L[o2 + 5] += b * w11;
    }
    static void addUniform(float[] L, double v) {
        if (v <= 0) return;
        float f = (float) v;
        rows(y -> { for (int i = y * W * 3, e = i + W * 3; i < e; i++) L[i] += f; });
    }
    /** drifting spectral dust specks (intro and logo backgrounds) */
    static void dust(float[] L, int f, double amount) {
        if (amount <= 0) return;
        for (int k = 0; k < 220; k++) {
            double hx = hash(k, 1), hy = hash(k, 2), vx = (hash(k, 3) - .5) * .5 * S, vy = -(.15 + .45 * hash(k, 4)) * S;
            double x = ((hx * W + f * vx) % W + W) % W, y = ((hy * H + f * vy) % H + H) % H;
            double tw = .5 + .5 * Math.sin(f * (.05 + .1 * hash(k, 5)) + 6.28 * hash(k, 6));
            double depth = .4 + .6 * hash(k, 7);
            blob(L, x, y, (.8 + 1.6 * depth) * S, spectral(hash(k, 8)), amount * .5 * tw * tw * depth);
        }
    }

    // ================================================================ logo and particles
    static Line LOGO;
    static float LX, LY, LW, LTOP, LBOTTOM, LCX, LCY;   // pen, width, bounds, centre
    static Mask LOGO_GI;                                 // "GI" only, same pen origin
    static Mask[] LOGO_GLOW;
    static void initLogo() {
        double size = .178 * H;
        LOGO = layout("SpectralGI", "Century Gothic", size, .02);
        LW = LOGO.width;
        LX = (W - LW) / 2f;
        LCX = W / 2f; LCY = .45f * H;
        float mid = (LOGO.top + LOGO.bottom) / 2;
        LY = LCY - mid;                     // baseline so that the ink is centred on LCY
        LTOP = LY + LOGO.top; LBOTTOM = LY + LOGO.bottom;
        int n = LOGO.glyph.length;
        // GI mask: rasterise the last two glyph outlines in the whole-line frame
        Font font = new Font("Century Gothic", Font.PLAIN, 10).deriveFont((float) size);
        GlyphVector gv = font.createGlyphVector(new FontRenderContext(new AffineTransform(), true, true), "SpectralGI");
        List<Shape> gi = new ArrayList<>();
        for (int i = n - 2; i < n; i++)
            gi.add(AffineTransform.getTranslateInstance(i * .02 * size, 0).createTransformedShape(gv.getGlyphOutline(i)));
        LOGO_GI = raster(gi, 0);
        Mask m = LOGO.whole;
        LOGO_GLOW = new Mask[]{m.blurred(Math.max(1, Math.round(2 * S))), m.blurred(Math.max(2, Math.round(9 * S))),
            m.blurred(Math.max(3, Math.round(34 * S)))};
    }
    /** the wordmark's colour at a pixel: cool white, "GI" in a spectral gradient */
    static float[] logoColour(int x, int y, float[] c) {
        float gi = at(LOGO_GI, (int) Math.round(x - LX - LOGO_GI.ox), (int) Math.round(y - LY - LOGO_GI.oy));
        float gx0 = LX + LOGO_GI.ox, gw = LOGO_GI.w;
        float[] sp = spectral(.05 + .9 * (x - gx0) / gw);
        c[0] = .93f * (1 - gi) + sp[0] * gi; c[1] = .96f * (1 - gi) + sp[1] * gi; c[2] = 1f * (1 - gi) + sp[2] * gi;
        return c;
    }

    static final class Particles {
        int n;
        float[] x0, y0, e, a, tx, ty, cr, cg, cb, sr, sg, sb, turns, ph, gvx, gvy;
        boolean[] glitter;
        float kFly, kArr;
    }
    static Particles P;
    static float[] EMIT;           // per-pixel emission frame of the disintegration
    static final float EY = .55f;  // vortex ellipse: y squashed
    static void initParticles() {
        EMIT = new float[W * H];
        rows(y -> {
            for (int x = 0; x < W; x++) {
                double rx = (x - LCX) / (W / 2.0), ry = (y - LCY) / (H / 2.0);
                double rn = Math.min(1, Math.sqrt(rx * rx + ry * ry) / 1.42);
                double nz = .6 * vnoise(x / (34.0 * S), y / (34.0 * S)) + .4 * vnoise(x / (9.0 * S) + 31, y / (9.0 * S) + 7);
                EMIT[y * W + x] = (float) (EMIT0 + (EMIT1 - 6 - EMIT0) * clamp01(.8 * (1 - rn) + .2 * nz));
            }
        });
        float[] src = grot.get(LAVA - GROT0 + 18);
        // targets: pixels of the wordmark, weighted by coverage
        Mask m = LOGO.whole;
        List<float[]> pts = new ArrayList<>();
        double area = 0;
        for (int y = 0; y < m.h; y++)
            for (int x = 0; x < m.w; x++) {
                float a = m.a[y * m.w + x];
                area += a;
                if (a > .35f) pts.add(new float[]{LX + m.ox + x, LY + m.oy + y});
            }
        Random r = new Random(5);
        Particles p = new Particles();
        int n = p.n = (int) (110_000 * S * S);
        p.x0 = new float[n]; p.y0 = new float[n]; p.e = new float[n]; p.a = new float[n]; p.tx = new float[n]; p.ty = new float[n];
        p.cr = new float[n]; p.cg = new float[n]; p.cb = new float[n]; p.sr = new float[n]; p.sg = new float[n]; p.sb = new float[n];
        p.turns = new float[n]; p.ph = new float[n]; p.gvx = new float[n]; p.gvy = new float[n]; p.glitter = new boolean[n];
        for (int i = 0; i < n; i++) {
            float x = r.nextFloat() * (W - 1), y = r.nextFloat() * (H - 1);
            p.x0[i] = x; p.y0[i] = y;
            p.e[i] = EMIT[(int) y * W + (int) x];
            float[] t = pts.get(r.nextInt(pts.size()));
            p.tx[i] = t[0] + r.nextFloat() - .5f; p.ty[i] = t[1] + r.nextFloat() - .5f;
            // the letters assemble left to right over the last second, the last ones land just before the lock
            p.a[i] = (float) Math.min(LOCK - 1.5, LOCK - 30 + 26 * (p.tx[i] - LX) / LW + 4 * (r.nextFloat() - .5));
            float cr = sample(src, x, y, 0), cg = sample(src, x, y, 1), cb = sample(src, x, y, 2);
            float lum = .2126f * cr + .7152f * cg + .0722f * cb;
            float k = (float) Math.pow(.5 / Math.max(.015, lum), .6);
            p.cr[i] = Math.min(3, cr * k); p.cg[i] = Math.min(3, cg * k); p.cb[i] = Math.min(3, cb * k);
            float[] sp = spectral((p.tx[i] - LX) / LW);
            p.sr[i] = sp[0]; p.sg[i] = sp[1]; p.sb[i] = sp[2];
            p.turns[i] = .55f + .35f * r.nextFloat();
            p.ph[i] = r.nextFloat() * 6.283f;
            p.glitter[i] = r.nextInt(14) == 0;
            double ang = r.nextDouble() * 6.283, sp2 = (.2 + .8 * r.nextDouble()) * .35 * S;
            p.gvx[i] = (float) (Math.cos(ang) * sp2); p.gvy[i] = (float) (Math.sin(ang) * sp2 - .08 * S);
        }
        p.kFly = 1.1f;
        p.kArr = (float) (1.3 * area / n);
        P = p;
        System.err.printf("particles: %d, logo area %.0f px, kArr %.3f%n", n, area, p.kArr);
    }
    static void particlePos(int i, double t, double[] out) {
        Particles p = P;
        if (t >= LOCK) {
            double d = p.glitter[i] ? t - LOCK : 0;
            out[0] = p.tx[i] + p.gvx[i] * d; out[1] = p.ty[i] + p.gvy[i] * d; return;
        }
        if (t <= p.e[i]) { out[0] = p.x0[i]; out[1] = p.y0[i]; return; }
        double u = Math.min(1, (t - p.e[i]) / (p.a[i] - p.e[i]));
        double qx0 = p.x0[i] - LCX, qy0 = (p.y0[i] - LCY) / EY, qxT = p.tx[i] - LCX, qyT = (p.ty[i] - LCY) / EY;
        double r0 = Math.hypot(qx0, qy0), rT = Math.hypot(qxT, qyT);
        double th0 = Math.atan2(qy0, qx0), thT = Math.atan2(qyT, qxT);
        double dth = thT - th0;
        while (dth > Math.PI) dth -= 2 * Math.PI;
        while (dth < -Math.PI) dth += 2 * Math.PI;
        double total = dth + 2 * Math.PI;   // one whole extra turn: must land exactly on the target angle
        double us = u * u * (3 - 2 * u);
        double th = th0 + total * us;
        double r = r0 + (rT - r0) * u * u * u;
        r *= 1 + .3 * (p.turns[i] - .5) * Math.sin(Math.PI * u) * (1 - u);
        double wig = 7 * S * (1 - u) * Math.min(1, (t - p.e[i]) / 6);
        out[0] = LCX + r * Math.cos(th) + wig * Math.sin(p.ph[i] + t * .21);
        out[1] = LCY + r * Math.sin(th) * EY + wig * Math.cos(p.ph[i] * 1.3 + t * .17) - 30 * S * Math.sin(Math.PI * Math.min(1, u * 1.6)) * (1 - u);
    }
    static void drawParticles(float[] L, int f) {
        Particles p = P;
        double[] a = new double[2], b = new double[2];
        for (int i = 0; i < p.n; i++) {
            if (f < p.e[i]) continue;
            double I, mix;
            if (f < LOCK) {
                double u = Math.min(1, (f - p.e[i]) / (p.a[i] - p.e[i]));
                double flash = Math.exp(-(f - p.e[i]) / 3.0);
                I = p.kFly * (1 + 2.5 * flash);
                I += (p.kArr - I) * smooth(.88, 1, u);
                if (f >= p.a[i]) I = p.kArr * (1 + .6 * Math.exp(-(f - p.a[i]) / 2.0));
                mix = smooth(.15, .85, u);
            } else {
                if (!p.glitter[i]) {
                    double k = 1 - smooth(LOCK, LOCK + 12, f);
                    if (k <= 0) continue;
                    I = p.kArr * k;
                } else {
                    double tw = .5 + .5 * Math.sin(f * .3 + p.ph[i] * 7);
                    I = 1.4 * (.25 + .75 * Math.exp(-(f - LOCK) / 40.0)) * tw * tw;
                }
                mix = 1;
            }
            float cr = (float) ((p.cr[i] * (1 - mix) + p.sr[i] * mix) * I), cg = (float) ((p.cg[i] * (1 - mix) + p.sg[i] * mix) * I),
                cb = (float) ((p.cb[i] * (1 - mix) + p.sb[i] * mix) * I);
            particlePos(i, Math.max(p.e[i], f - .7), a);
            particlePos(i, f, b);
            double dx = b[0] - a[0], dy = b[1] - a[1], len = Math.hypot(dx, dy);
            int steps = (int) Math.min(400, Math.max(1, Math.ceil(len)));
            float w = 1f / steps;
            for (int s = 0; s < steps; s++) {
                double t = (s + .5) / steps;
                splat(L, a[0] + dx * t, a[1] + dy * t, cr * w, cg * w, cb * w);
            }
        }
    }
    static void drawLogo(float[] L, int f) {
        if (f < LOCK - 1) return;
        double k = f < LOCK ? .25 : smooth(LOCK - 1, LOCK + 5, f);
        double breathe = 1 + .04 * Math.sin(2 * Math.PI * (f - LOCK) / 96.0);
        double ca = 14 * S * Math.exp(-(f - LOCK) / 5.0);
        double glint0 = LOCK + 12, glintT = 30;
        Shade glint = (x, y) -> {
            if (f < glint0 || f > glint0 + glintT) return 1;
            double xs = LX - .25 * LW + 1.5 * LW * (f - glint0) / glintT + .35 * (y - LCY);
            return (float) (1 + 2.2 * Math.exp(-Math.pow((x - xs) / (.045 * LW), 2)));
        };
        float[] c = new float[3];
        Tint tint = (x, y, o) -> logoColour(x, y, o);
        float fill = (float) (3.0 * k * breathe);
        // chromatic split at the lock: draw the fill per channel with horizontal offsets
        float[] red = {1, 0, 0}, green = {0, 1, 0}, blue = {0, 0, 1};
        for (int ch = 0; ch < 3; ch++) {
            final int cc = ch;
            double off = ch == 0 ? ca : ch == 2 ? -ca : 0;
            Tint t1 = (x, y, o) -> { logoColour(x, y, c4(o)); float v = o[cc]; o[0] = o[1] = o[2] = 0; o[cc] = v; };
            stamp(L, LOGO.whole, LX + off, LY, null, fill, LIGHT, glint, t1);
        }
        double gk = k * breathe;
        stamp(L, LOGO_GLOW[0], LX, LY, null, (float) (.55 * gk), LIGHT, null, tint);
        stamp(L, LOGO_GLOW[1], LX, LY, null, (float) (.4 * gk), LIGHT, null, (x, y, o) -> rainbowGlow(x, o));
        stamp(L, LOGO_GLOW[2], LX, LY, null, (float) (.22 * gk), LIGHT, null, (x, y, o) -> rainbowGlow(x, o));
        // underline: the light line again, spanning the wordmark
        double ul = smooth(LOCK + 6, LOCK + 26, f);
        hline(L, LCX, LBOTTOM + .05 * H, LW / 2 * easeOut((f - LOCK - 6) / 20.0), .55 * ul, 1.0 * S, 5 * S, true);
        if (f >= LOCK && f < LOCK + 40) {
            // shockwave ring and flash
            double rr = (f - LOCK + 1) * .05 * H, wdt = (3 + .9 * (f - LOCK)) * S, inten = .22 * Math.exp(-(f - LOCK) / 7.0);
            rows(y -> {
                for (int x = 0; x < W; x++) {
                    double d = Math.hypot(x - LCX, (y - LCY) / .8);
                    int o = (y * W + x) * 3;
                    for (int cc = 0; cc < 3; cc++) {
                        double rc = rr * (cc == 0 ? 1.03 : cc == 2 ? .97 : 1);
                        L[o + cc] += (float) (inten * Math.exp(-Math.pow((d - rc) / wdt, 2)));
                    }
                }
            });
            addUniform(L, .3 * Math.exp(-(f - LOCK) / 1.5));
        }
    }
    static float[] c4(float[] o) { return o; }
    static void rainbowGlow(int x, float[] o) {
        float[] s = spectral((x - LX) / LW);
        o[0] = s[0]; o[1] = s[1]; o[2] = s[2];
    }

    // ================================================================ the picture
    static float[] black() { return frame(); }
    /** the footage layer of frame f (linear), transitions included */
    static float[] footage(int f) {
        if (f < CATH0) return black();
        if (f < OPEN1) {
            double u = (f - CATH0 + 1) / 48.0;
            float[] img = lens(cath.get(f - CATH0), 1 + .08 * (1 - easeOut(u)), 0, 0, 1);
            return slit(img, (H / 2.0 + 30 * S) * easeInOut(u));
        }
        if (f < WIPE0) return cath.get(f - CATH0);
        if (f < WIPE1) return wipe(cath.get(f - CATH0), sak.get(SAK_SRC + f - SAK0), easeInOut((f - WIPE0 + .5) / 24.0));
        if (f < DEF0) return sak.get(SAK_SRC + f - SAK0);
        if (f < DEF1) return defocus(sak.get(SAK_SRC + f - SAK0), harb.get(Math.max(0, f - HARB0)), (f - DEF0 + .5) / 24.0);
        if (f < VILL0) return harb.get(f - HARB0);
        if (f < DISS1) return dissolve(harb.get(f - HARB0), vill.get(f - VILL0), (f - VILL0 + .5) / 24.0);
        if (f < PUSH0) return vill.get(f - VILL0);
        if (f < GROT0) {   // a gentle push-in that fades to black
            double u = easeInOut((f - PUSH0 + 1) / 12.0);
            return lens(vill.get(f - VILL0), 1 + .03 * u, 0, 0, Math.pow(1 - u, 1.5));
        }
        if (f < SLIT1) {   // the line opens onto the grotto, decelerating
            double v = easeOut((f - GROT0 + 1) / 18.0);
            float[] img = lens(grot.get(f - GROT0), 1.04 - .04 * v, 0, 0, 1);
            return slit(img, (H / 2.0 + 30 * S) * v);
        }
        float[] g = grot.get(Math.min(240, f - GROT0));
        if (f < EMIT0) return g;
        if (f >= EMIT1 + 4) return black();
        float[] out = frame();
        rows(y -> {
            for (int x = 0; x < W; x++) {
                float vis = smooth(-1.5, 1.5, EMIT[y * W + x] - f);
                int o = (y * W + x) * 3;
                out[o] = g[o] * vis; out[o + 1] = g[o + 1] * vis; out[o + 2] = g[o + 2] * vis;
            }
        });
        return out;
    }
    static float[] slit(float[] img, double half) {
        float[] out = frame();
        double feather = 5 * S, cy = H / 2.0;
        rows(y -> {
            float m = smooth(half + feather, half - feather, Math.abs(y + .5 - cy));
            if (m <= 0) return;
            for (int i = y * W * 3, e = i + W * 3; i < e; i++) out[i] = img[i] * m;
        });
        return out;
    }
    /** soft diagonal wipe, left to right, new shot b behind it; both images drift with the edge (parallax) */
    static double wipeEdge(double u, double y) { return -.15 * W + 1.3 * W * u + (y - H / 2.0) * .18; }
    static float[] wipe(float[] a, float[] b, double u) {
        float[] out = frame();
        double soft = .05 * W, sb = -.035 * W * (1 - u), sa = .02 * W * u;
        rows(y -> {
            double xe = wipeEdge(u, y);
            for (int x = 0; x < W; x++) {
                float m = smooth(xe - soft, xe + soft, x);
                int o = (y * W + x) * 3;
                for (int c = 0; c < 3; c++) {
                    float va = m > 0 ? sample(a, x - sa, y, c) : 0, vb = m < 1 ? sample(b, x - sb, y, c) : 0;
                    out[o + c] = vb * (1 - m) + va * m;
                }
            }
        });
        return out;
    }
    /** defocus dissolve: a softens and pushes in, b arrives soft and settles into focus */
    static float[] defocus(float[] a, float[] b, double u) {
        float[] a2 = lens(a, 1 + .05 * smooth(0, 1, u), 0, 0, 1), b2 = lens(b, 1.05 - .05 * smooth(0, 1, u), 0, 0, 1);
        float[] sa = soft(a2), sb = soft(b2);
        float ka = smooth(0, .6, u), kb = 1 - smooth(.4, 1, u), w = smooth(.25, .75, u);
        float[] out = frame();
        rows(y -> {
            for (int i = y * W * 3, e = i + W * 3; i < e; i++) {
                float va = a2[i] + (sa[i] - a2[i]) * ka, vb = b2[i] + (sb[i] - b2[i]) * kb;
                out[i] = va + (vb - va) * w;
            }
        });
        return out;
    }
    /** a strongly blurred copy: quarter resolution box blur, bilinear upsample */
    static float[] soft(float[] img) {
        int w = W / 4, h = H / 4;
        float[][] q = new float[3][w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++)
                for (int c = 0; c < 3; c++) {
                    float acc = 0;
                    for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) acc += img[((y * 4 + j) * W + x * 4 + i) * 3 + c];
                    q[c][y * w + x] = acc / 16;
                }
        });
        for (int c = 0; c < 3; c++) boxBlur(q[c], w, h, Math.max(1, Math.round(7 * S)));
        float[] out = frame();
        rows(y -> {
            double sy = Math.min(h - 1.001, Math.max(0, (y + .5) / 4 - .5));
            int y0 = (int) sy; float fy = (float) (sy - y0);
            for (int x = 0; x < W; x++) {
                double sx = Math.min(w - 1.001, Math.max(0, (x + .5) / 4 - .5));
                int x0 = (int) sx; float fx = (float) (sx - x0);
                int i = y0 * w + x0;
                for (int c = 0; c < 3; c++) {
                    float[] a = q[c];
                    out[(y * W + x) * 3 + c] = (a[i] * (1 - fx) + a[i + 1] * fx) * (1 - fy) + (a[i + w] * (1 - fx) + a[i + w + 1] * fx) * fy;
                }
            }
        });
        return out;
    }
    static float[] dissolve(float[] a, float[] b, double u) {
        float[] out = frame();
        rows(y -> {
            for (int x = 0; x < W; x++) {
                int o = (y * W + x) * 3;
                double lum = .2126 * b[o] + .7152 * b[o + 1] + .0722 * b[o + 2];
                double ld = Math.sqrt(Math.min(1, lum * 2.2));
                float w = smooth(0, 1, u * 1.75 - .75 + .75 * ld);
                for (int c = 0; c < 3; c++) out[o + c] = a[o + c] * (1 - w) + b[o + c] * w;
            }
        });
        return out;
    }

    /** the shared light layer (hdr, added with an exponential "screen") */
    static float[] lights(int f, float[] base) {
        float[] L = frame();
        boolean any = false;
        // intro dust and the line
        if (f < OPEN1 + 12) { dust(L, f, .55 * smooth(0, 30, f) * (1 - smooth(CATH0, OPEN1, f))); any = true; }
        if (f >= LINE0 && f < OPEN1) {
            double grow = easeOut((f - LINE0) / 34.0), half = .3 * W * grow * (1 + .1 * smooth(46, 136, f));
            half += (W * .75 - half) * smooth(130, 160, f);
            double inten = .9 + .5 * smooth(120, 143, f) + .15 * Math.sin(f * .35);
            if (f < CATH0) hline(L, W / 2.0, H / 2.0, half, inten, 1.3 * S, 6 * S, true);
            else {
                double u = (f - CATH0 + 1) / 48.0, open = (H / 2.0 + 30 * S) * easeInOut(u), k = inten * (1 - smooth(.25, 1, u));
                hline(L, W / 2.0, H / 2.0 - open, half, k, 1.3 * S, 6 * S, true);
                hline(L, W / 2.0, H / 2.0 + open, half, k, 1.3 * S, 6 * S, true);
            }
            if (f < 48) {   // photon heads at the growing ends
                double hk = 2.5 * (1 - smooth(30, 48, f));
                blob(L, W / 2.0 - half, H / 2.0, 3 * S, new float[]{1, .9f, .8f}, hk);
                blob(L, W / 2.0 + half, H / 2.0, 3 * S, new float[]{.8f, .9f, 1}, hk);
            }
            any = true;
        }
        if (f >= OPEN1 - 2 && f < OPEN1 + 10) { addUniform(L, .12 * Math.exp(-Math.abs(f - OPEN1) / 3.0)); any = true; }
        // a hairline of light along the wipe's edge
        if (f >= WIPE0 && f < WIPE1) {
            double p = (f - WIPE0 + .5) / 24.0, u = easeInOut(p), k = .8 * Math.sin(Math.PI * p);
            rows(y -> {
                double xe = wipeEdge(u, y);
                int x0 = Math.max(0, (int) (xe - 80 * S)), x1 = Math.min(W - 1, (int) (xe + 80 * S));
                for (int x = x0; x <= x1; x++) {
                    double d = Math.abs(x - xe);
                    double v = k * (Math.exp(-Math.pow(d / (1.2 * S), 2)) + .12 * Math.exp(-d / (14 * S)));
                    int o = (y * W + x) * 3;
                    L[o] += (float) v; L[o + 1] += (float) (v * .97); L[o + 2] += (float) (v * .93);
                }
            });
            any = true;
        }
        if (f >= SURFACE - 1 && f < SURFACE + 14) { addUniform(L, .08 * Math.exp(-Math.abs(f - SURFACE) / 3.0)); any = true; }
        if (f >= VILL0 && f < DISS1) {
            double u = (f - VILL0 + .5) / 24.0;
            bloom(base, L, .2f, (float) (.4 * Math.sin(Math.PI * u)), (float) (.25 * Math.sin(Math.PI * u)));
            any = true;
        }
        // the line returns in the dark and opens onto the grotto (the drop)
        if (f >= PUSH0 + 4 && f < SLIT1) {
            double inten = f < GROT0 ? .9 * smooth(PUSH0 + 4, GROT0, f) : .9 * (1 - smooth(GROT0 + 2, SLIT1, f));
            double half = W * (.22 + .5 * easeOut((f - PUSH0 - 4) / 16.0));
            double open = f < GROT0 ? 0 : (H / 2.0 + 30 * S) * easeOut((f - GROT0 + 1) / 18.0);
            hline(L, W / 2.0, H / 2.0 - open, half, inten, 1.2 * S, 5 * S, true);
            if (open > 0) hline(L, W / 2.0, H / 2.0 + open, half, inten, 1.2 * S, 5 * S, true);
            any = true;
        }
        if (f >= LAVA - 2 && f < LAVA + 16) { addUniform(L, .05 * Math.exp(-Math.abs(f - LAVA) / 4.0)); any = true; }
        // disintegration edge, particles, logo
        if (f >= EMIT0 && f < EMIT1 + 6) {
            rows(y -> {
                for (int x = 0; x < W; x++) {
                    float e = EMIT[y * W + x];
                    double d = (f - e) / .7;
                    if (d < -3 || d > 3) continue;
                    double v = .45 * Math.exp(-d * d);
                    float[] sp = spectral(vnoise(x / (40.0 * S), y / (40.0 * S)));
                    int o = (y * W + x) * 3;
                    for (int c = 0; c < 3; c++) L[o + c] += (float) (v * (.5 + .5 * sp[c]));
                }
            });
            any = true;
        }
        if (f >= EMIT0) { drawParticles(L, f); any = true; }
        if (f >= LOCK - 30) {
            dust(L, f, .45 * smooth(LOCK - 30, LOCK + 30, f));
            // haze behind the wordmark
            double hz = .035 * smooth(LOCK - 4, LOCK + 24, f);
            if (hz > 0) rows(y -> {
                for (int x = 0; x < W; x++) {
                    double v = hz * Math.exp(-Math.pow((x - LCX) / (.42 * W), 2) - Math.pow((y - LCY) / (.22 * H), 2));
                    float[] sp = spectral((x - LX) / LW);
                    int o = (y * W + x) * 3;
                    for (int c = 0; c < 3; c++) L[o + c] += (float) (v * (.55 + .45 * sp[c]));
                }
            });
            drawLogo(L, f);
            any = true;
        }
        if (any && f >= EMIT0) bloom(L, L, .0f, .6f, .35f);
        else if (any) bloom(L, L, .0f, .35f, .2f);
        return any ? L : null;
    }

    // ================================================================ per-language text
    record Shot(int from, int to, String index, String zh, String en, String tag) { }
    static final Shot[] SHOTS = {
        new Shot(204, 318, "01", "雾中光束 · 彩色玻璃", "Light shafts in fog · stained glass", "VOLUMETRIC SCATTERING"),
        new Shot(360, 510, "02", "水下焦散 · 花间光束", "Caustics under water · shafts through the blossoms", "CAUSTICS · REFRACTION"),
        new Shot(552, 684, "03", "月夜港湾 · 灯笼与倒影", "Harbour at night · lanterns and reflections", "MOONLIGHT · REFLECTIONS"),
        new Shot(732, 846, "04", "村庄窗光 · 多光源", "Village windows · many lights", "MANY-LIGHT SAMPLING"),
        new Shot(888, 1056, "05", "冰洞到熔岩 · 自发光与间接光", "From ice grotto to lava · emissive and indirect light",
            "EMISSION · GLOBAL ILLUMINATION")};
    static final float[] WHITE = {1, 1, 1}, SHADOW = {.6f, 0, 0};

    static void textLayer(float[] out, int f, String lang) {
        boolean zh = lang.equals("zh");
        // intro
        if (f < CATH0) {
            Line t1 = zh ? text("当光拥有了形状", "Microsoft YaHei UI Light", .062 * H, .28) : text("WHEN LIGHT TAKES SHAPE", "Century Gothic", .044 * H, .32);
            Line t2 = zh ? text("Minecraft 光谱路径追踪器", "Microsoft YaHei UI Light", .022 * H, .3)
                : text("A SPECTRAL PATH TRACER FOR MINECRAFT", "Bahnschrift", .017 * H, .42);
            staggered(out, t1, W / 2.0, H / 2.0 - .045 * H, f, 44, 28, 116, 12, .92f);
            double a2 = smooth(64, 86, f) * (1 - smooth(116, 132, f));
            if (a2 > 0) {
                double extra = .25 * .022 * H * (1 - easeOut((f - 64) / 44.0));
                int n = t2.glyph.length;
                double x0 = (W - t2.width) / 2.0;
                for (int i = 0; i < n; i++)
                    stamp(out, t2.glyph[i], x0 + t2.pen[i] + (i - (n - 1) / 2.0) * extra, H / 2.0 + .06 * H, new float[]{.32f, .34f, .38f},
                        (float) a2, SCREEN, null, null);
            }
        }
        // lower thirds
        for (Shot s : SHOTS) if (f >= s.from && f < s.to) caption(out, f, s, zh);
        // end card
        if (f >= LOCK + 20) {
            double fade = 1 - smooth(FADE0, TOTAL - 8, f);
            Line l1 = zh ? text("当光拥有了形状", "Microsoft YaHei UI Light", .036 * H, .45) : text("WHEN LIGHT TAKES SHAPE", "Century Gothic", .027 * H, .5);
            staggered(out, l1, W / 2.0, LBOTTOM + .135 * H, f, LOCK + 22, 26, 99999, 12, (float) (.9 * fade));
            Line l2 = zh ? text("Minecraft 光谱路径追踪器   ·   github.com/aidenljk/SpectralGI", "Microsoft YaHei UI Light", .019 * H, .08)
                : text("A spectral path tracer for Minecraft   ·   github.com/aidenljk/SpectralGI", "Segoe UI Semilight", .019 * H, .05);
            double a2 = smooth(LOCK + 50, LOCK + 70, f) * fade;
            stamp(out, l2.whole, (W - l2.width) / 2.0, LBOTTOM + .205 * H, new float[]{.36f, .38f, .42f}, (float) a2, SCREEN, null, null);
            Line l3 = zh ? text("全部画面由 SpectralGI 离线渲染  ·  DLSS 光线重建（DLAA）降噪  ·  2560×1440", "Microsoft YaHei UI Light", .0145 * H, .06)
                : text("All footage rendered offline by SpectralGI  ·  denoised with DLSS Ray Reconstruction (DLAA)  ·  2560×1440", "Segoe UI Semilight", .0145 * H, .04);
            double a3 = smooth(LOCK + 66, LOCK + 90, f) * fade;
            stamp(out, l3.whole, (W - l3.width) / 2.0, .935 * H, new float[]{.14f, .15f, .17f}, (float) a3, SCREEN, null, null);
        }
    }
    /** glyph-by-glyph reveal (rise, de-blur, glow flash) and exit (lift, blur, fade) */
    static void staggered(float[] out, Line t, double cx, double baseline, int f, int in0, int inSpread, int out0, int outSpread, float level) {
        int n = t.glyph.length;
        double x0 = cx - t.width / 2.0;
        for (int i = 0; i < n; i++) {
            double si = in0 + (n > 1 ? i * inSpread / (n - 1.0) : 0), k = (f - si) / 20.0;
            if (k <= 0) continue;
            double p = easeOut(k), oi = out0 + (n > 1 ? i * outSpread / (n - 1.0) : 0), q = clamp01((f - oi) / 14.0);
            double alpha = p * (1 - q) * level;
            if (alpha <= 0) continue;
            double dy = .014 * H * (1 - p) - .012 * H * q, blur = Math.max(1 - p, q);
            double x = x0 + t.pen[i], y = baseline + dy;
            Mask g = t.glyph[i];
            float flash = (float) (.5 * Math.sin(Math.PI * Math.min(1, k)));
            stamp(out, g, x, y, WHITE, (float) (alpha * (1 - blur)), SCREEN, null, null);
            // blurred copy: whole-line blurred masks cannot be split per glyph, so blur via a wider glyph stamp
            if (blur > .02 || flash > .02) {
                Mask gb = glyphBlur(t, i);
                stamp(out, gb, x, y, WHITE, (float) (alpha * Math.max(blur, flash) * .9), SCREEN, null, null);
            }
        }
    }
    static final Map<Mask, Mask> GLYPH_BLUR = new HashMap<>();
    static Mask glyphBlur(Line t, int i) {
        return GLYPH_BLUR.computeIfAbsent(t.glyph[i], g -> g.blurred(Math.max(1, Math.round(g.h * .06f))));
    }
    static void caption(float[] out, int f, Shot s, boolean zh) {
        int k = f - s.from, k2 = s.to - f;
        double outK = clamp01(k2 / 10.0), inK = clamp01(k / 8.0);
        double x0 = .055 * W, yi = .795 * H, ym = .855 * H, yt = .897 * H;
        // a soft dark patch behind the text for legibility
        double patch = .38 * smooth(0, 14, k) * outK;
        rows(y -> {
            double gy = Math.exp(-Math.pow((y - .85 * H) / (.11 * H), 2));
            if (gy < .01) return;
            for (int x = 0; x < W * .7; x++) {
                double v = patch * gy * Math.exp(-Math.pow((x - .2 * W) / (.3 * W), 2));
                int o = (y * W + x) * 3;
                float m = (float) (1 - v);
                out[o] *= m; out[o + 1] *= m; out[o + 2] *= m;
            }
        });
        Line idx = text(s.index, "Bahnschrift", .021 * H, .1);
        stamp(out, idx.whole, x0, yi, new float[]{.85f, .87f, .9f}, (float) (inK * outK), SCREEN, null, null);
        // spectral rule after the index
        double lx0 = x0 + idx.width + .012 * W, len = .07 * W * easeOut(k / 14.0) * (k2 < 10 ? easeOut(k2 / 10.0) : 1);
        double ly = yi - .0075 * H;
        IntStream.rangeClosed((int) (ly - 3 * S), (int) (ly + 3 * S)).parallel().forEach(y -> {
            for (int x = (int) lx0; x < lx0 + len && x < W; x++) {
                float[] sp = spectral((x - lx0) / (.07 * W));
                double v = Math.exp(-Math.pow((y - ly) / (1.1 * S), 2)) * .9;
                int o = (y * W + x) * 3;
                for (int c = 0; c < 3; c++) out[o + c] = (float) (1 - (1 - out[o + c]) * (1 - v * sp[c]));
            }
        });
        Line main = zh ? text(s.zh, "Microsoft YaHei UI", .036 * H, .06) : text(s.en, "Segoe UI Semilight", .036 * H, .01);
        double p = easeOut((k - 4) / 16.0), dx = -16 * S * (1 - p) - 10 * S * (1 - outK);
        double edge = x0 - 20 * S + (main.width + 80 * S) * p;
        Shade reveal = (x, y) -> smooth(edge, edge - 50 * S, x);
        float am = (float) outK;
        stamp(out, main.shadow, x0 + dx + 2 * S, ym + 3 * S, SHADOW, am * .8f, DARKEN, reveal, null);
        stamp(out, main.whole, x0 + dx, ym, new float[]{.95f, .95f, .95f}, am, SCREEN, reveal, null);
        Line tag = text(s.tag, "Bahnschrift", .0155 * H, .3);
        double at = smooth(10, 24, k) * outK * .75;
        stamp(out, tag.shadow, x0 + dx + 2 * S, yt + 2 * S, SHADOW, (float) (at * .6), DARKEN, null, null);
        stamp(out, tag.whole, x0 + dx, yt, new float[]{.42f, .45f, .5f}, (float) at, SCREEN, null, null);
    }

    // ================================================================ output
    static float[] compose(int f) {
        float[] base = footage(f);
        float[] L = lights(f, base);
        float[] out = base == null ? frame() : base.clone();
        if (L != null) rows(y -> {
            for (int i = y * W * 3, e = i + W * 3; i < e; i++) out[i] = 1 - (1 - Math.min(1, out[i])) * (float) Math.exp(-L[i]);
        });
        return out;
    }
    static void finish(float[] out, int f) {
        double k = 1 - smooth(FADE0, TOTAL - 6, f);
        if (k < 1) { float m = (float) k; rows(y -> { for (int i = y * W * 3, e = i + W * 3; i < e; i++) out[i] *= m; }); }
    }
    static byte[] toRgb48(float[] img, byte[] buf) {
        rows(y -> {
            for (int i = y * W * 3, e = i + W * 3; i < e; i++) {
                int v = enc16(img[i]);
                buf[2 * i] = (byte) v; buf[2 * i + 1] = (byte) (v >> 8);
            }
        });
        return buf;
    }
    static void png(float[] img, Path file) throws IOException {
        BufferedImage bi = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                int o = (y * W + x) * 3;
                bi.setRGB(x, y, (enc16(img[o]) >> 8) << 16 | (enc16(img[o + 1]) >> 8) << 8 | enc16(img[o + 2]) >> 8);
            }
        ImageIO.write(bi, "png", file.toFile());
    }

    public static void main(String[] a) throws Exception {
        CLIPS = Path.of(a[0]);
        Path out = Path.of(a[1]);
        FF = a[2];
        double scale = Double.parseDouble(System.getProperty("scale", "1"));
        W = (int) Math.round(2560 * scale / 4) * 4; H = (int) Math.round(1440 * scale / 4) * 4; S = H / 1440f;
        String[] langs = System.getProperty("langs", "zh,en").split(",");
        Files.createDirectories(out);
        cath = new Clip("cathedral-nave", 193); sak = new Clip("sakura-stream", 241); harb = new Clip("harbor-glide", 193);
        vill = new Clip("harbor-village", 193); grot = new Clip("grotto-push", 241);
        initLogo();
        String pngs = System.getProperty("png");
        int from = Integer.getInteger("from", 0), to = Integer.getInteger("to", TOTAL);
        boolean needParticles = pngs != null ? java.util.Arrays.stream(pngs.split(",")).mapToInt(Integer::parseInt).anyMatch(f -> f >= EMIT0) : to > EMIT0;
        if (needParticles) initParticles();
        if (pngs != null) {
            for (String s : pngs.split(",")) {
                int f = Integer.parseInt(s.trim());
                float[] common = compose(f);
                for (String lang : langs) {
                    float[] img = common.clone();
                    textLayer(img, f, lang);
                    finish(img, f);
                    png(img, out.resolve(lang + "-" + f + ".png"));
                }
                System.err.println("frame " + f);
            }
            return;
        }
        Process[] enc = new Process[langs.length];
        OutputStream[] os = new OutputStream[langs.length];
        for (int k = 0; k < langs.length; k++) {
            ProcessBuilder pb = new ProcessBuilder(FF, "-y", "-v", "error", "-f", "rawvideo", "-pix_fmt", "rgb48le", "-s", W + "x" + H,
                "-r", "24", "-i", "-", "-vf", "scale=out_color_matrix=bt709:out_range=tv,setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv",
                "-c:v", "prores_ks", "-profile:v", "3", "-pix_fmt", "yuv422p10le", "-vendor", "apl0",
                out.resolve("master-" + langs[k] + (from > 0 || to < TOTAL ? "-" + from + "-" + to : "") + ".mov").toString());
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            enc[k] = pb.start();
            os[k] = new BufferedOutputStream(enc[k].getOutputStream(), 1 << 22);
        }
        byte[] buf = new byte[W * H * 6];
        long t0 = System.nanoTime();
        for (int f = from; f < to; f++) {
            float[] common = compose(f);
            for (int k = 0; k < langs.length; k++) {
                float[] img = common.clone();
                textLayer(img, f, langs[k]);
                finish(img, f);
                os[k].write(toRgb48(img, buf));
            }
            if (f % 24 == 0) System.err.printf("frame %d  %.1f s%n", f, (System.nanoTime() - t0) / 1e9);
        }
        for (int k = 0; k < langs.length; k++) { os[k].close(); if (enc[k].waitFor() != 0) throw new IOException("encoder failed"); }
        for (Clip c : new Clip[]{cath, sak, harb, vill, grot}) c.close();
        System.err.printf("done %d frames in %.0f s%n", to - from, (System.nanoTime() - t0) / 1e9);
    }
}
