import java.awt.image.BufferedImage;
import java.io.File;
import java.util.*;
import javax.imageio.ImageIO;

/**
 * Frame-to-frame stability of a still view from consecutive screenshots (Benchmark -Dspectralgi.qaBurst=N):
 * per consecutive pair the global translation (least-squares optical flow on luminance, pixels), the mean absolute
 * luminance change (0..255) and the mean brightness. A still camera should give shifts near 0; an oscillating shift
 * is image jitter, a large mean change without shift is shimmer / noise, a drifting mean is exposure pumping.
 * java FrameJitter.java <dir> [crop: x0 y0 x1 y1 as fractions]
 */
public final class FrameJitter {
    static float[] lum(BufferedImage im, int x0, int y0, int x1, int y1) {
        int w = x1 - x0, h = y1 - y0; float[] l = new float[w * h];
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            int c = im.getRGB(x0 + x, y0 + y);
            l[y * w + x] = .2126f * ((c >> 16) & 255) + .7152f * ((c >> 8) & 255) + .0722f * (c & 255);
        }
        return l;
    }
    public static void main(String[] a) throws Exception {
        File[] files = new File(a[0]).listFiles((d, n) -> n.startsWith("burst-") && n.endsWith(".png"));
        Arrays.sort(files);
        BufferedImage first = ImageIO.read(files[0]);
        double fx0 = a.length > 4 ? Double.parseDouble(a[1]) : .1, fy0 = a.length > 4 ? Double.parseDouble(a[2]) : .1;
        double fx1 = a.length > 4 ? Double.parseDouble(a[3]) : .9, fy1 = a.length > 4 ? Double.parseDouble(a[4]) : .9;
        int x0 = (int) (fx0 * first.getWidth()), y0 = (int) (fy0 * first.getHeight()), x1 = (int) (fx1 * first.getWidth()), y1 = (int) (fy1 * first.getHeight());
        int w = x1 - x0, h = y1 - y0;
        float[] prev = lum(first, x0, y0, x1, y1);
        double sumShift = 0, sumMad = 0, maxShift = 0; int n = 0;
        List<String> rows = new ArrayList<>();
        double[] means = new double[files.length];
        means[0] = mean(prev);
        for (int f = 1; f < files.length; ++f) {
            float[] cur = lum(ImageIO.read(files[f]), x0, y0, x1, y1);
            // least squares: (I1 - I0) ~ -(Ix dx + Iy dy), gradients from the average image
            double a11 = 0, a12 = 0, a22 = 0, b1 = 0, b2 = 0, mad = 0;
            for (int y = 1; y < h - 1; ++y) for (int x = 1; x < w - 1; ++x) {
                int i = y * w + x;
                double ix = .25 * (prev[i + 1] - prev[i - 1] + cur[i + 1] - cur[i - 1]);
                double iy = .25 * (prev[i + w] - prev[i - w] + cur[i + w] - cur[i - w]);
                double it = cur[i] - prev[i];
                a11 += ix * ix; a12 += ix * iy; a22 += iy * iy; b1 -= ix * it; b2 -= iy * it;
                mad += Math.abs(it);
            }
            double det = a11 * a22 - a12 * a12;
            double dx = det != 0 ? (a22 * b1 - a12 * b2) / det : 0, dy = det != 0 ? (a11 * b2 - a12 * b1) / det : 0;
            // tearing: the horizontal shift per horizontal band (top to bottom) disagrees within one frame
            int bands = Integer.getInteger("bands", 0);
            if (bands > 0) {
                StringBuilder bs = new StringBuilder();
                double lo = 1e9, hi = -1e9;
                for (int k = 0; k < bands; ++k) {
                    double s11 = 0, s1 = 0;
                    for (int y = Math.max(1, k * h / bands); y < Math.min(h - 1, (k + 1) * h / bands); ++y) for (int x = 1; x < w - 1; ++x) {
                        int i = y * w + x;
                        double ix = .25 * (prev[i + 1] - prev[i - 1] + cur[i + 1] - cur[i - 1]);
                        s11 += ix * ix; s1 -= ix * (cur[i] - prev[i]);
                    }
                    double bx = s11 > 0 ? s1 / s11 : 0;
                    lo = Math.min(lo, bx); hi = Math.max(hi, bx);
                    bs.append(String.format(Locale.ROOT, "%+.1f ", bx));
                }
                rows.add(String.format(Locale.ROOT, "%3d bands dx: %s (spread %.2f)", f, bs, hi - lo));
            }
            double s = Math.hypot(dx, dy);
            mad /= (double) (w - 2) * (h - 2);
            means[f] = mean(cur);
            rows.add(String.format(Locale.ROOT, "%3d shift %+.3f %+.3f px  |change| %.2f  mean %.2f", f, dx, dy, mad, means[f]));
            sumShift += s; sumMad += mad; maxShift = Math.max(maxShift, s); ++n;
            prev = cur;
        }
        for (String r : rows) System.out.println(r);
        double mMin = Arrays.stream(means).min().orElse(0), mMax = Arrays.stream(means).max().orElse(0);
        System.out.printf(Locale.ROOT, "pairs %d: mean |shift| %.3f px, max %.3f px; mean |change| %.2f; brightness %.2f..%.2f%n",
                n, sumShift / n, maxShift, sumMad / n, mMin, mMax);
    }
    static double mean(float[] l) { double s = 0; for (float v : l) s += v; return s / l.length; }
}
