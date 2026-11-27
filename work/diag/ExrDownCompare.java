import java.nio.file.*;

/**
 * Full-size raw renders (beauty.exr, W x H) against a half-size reference (W/2 x H/2): each render is 2x2 box-filtered,
 * then relMSE / clamped relMSE / pixels off by > 3x / mean ratio as ExrMse, plus the same split into the darkest and
 * brightest halves of the reference (where the error lives).
 * java ExrDownCompare.java <W> <H> <reference W/2 x H/2 .exr> <a.exr> [<b.exr> ...]
 */
public final class ExrDownCompare {
    public static void main(String[] a) throws Exception {
        int W = Integer.parseInt(a[0]), H = Integer.parseInt(a[1]), w = W / 2, h = H / 2;
        double[][] ref = ExrOutliers.rgb(Path.of(a[2]), w, h);
        double[] r = new double[w * h]; double mean = 0;
        for (int i = 0; i < r.length; ++i) { r[i] = ExrOutliers.lum(ref[i]); mean += r[i]; }
        mean /= r.length;
        double floor2 = Math.pow(.05 * mean, 2);
        double[] sorted = r.clone(); java.util.Arrays.sort(sorted); double median = sorted[r.length / 2];
        for (int k = 3; k < a.length; ++k) {
            double[][] full = ExrOutliers.rgb(Path.of(a[k]), W, H);
            double e = 0, ec = 0, m = 0, eDark = 0, eBright = 0; int flies = 0, nDark = 0, nBright = 0;
            for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                // ExrOutliers.rgb rows: index (row from the file) * width + x, consistent between the two images
                double v = 0;
                for (int dy = 0; dy < 2; ++dy) for (int dx = 0; dx < 2; ++dx) v += ExrOutliers.lum(full[(2 * y + dy) * W + 2 * x + dx]);
                v *= .25; m += v;
                int i = y * w + x; double d2 = (v - r[i]) * (v - r[i]) / (r[i] * r[i] + floor2);
                e += d2; ec += Math.min(d2, 1); if (d2 > 9) ++flies;
                if (r[i] < median) { eDark += Math.min(d2, 1); ++nDark; } else { eBright += Math.min(d2, 1); ++nBright; }
            }
            int n = w * h;
            System.out.printf("%-80s relMSE %.4f clamped %.5f (dark half %.5f, bright half %.5f) >3x %d mean ratio %.4f%n", a[k], e / n, ec / n,
                    eDark / nDark, eBright / nBright, flies, m / n / mean);
        }
    }
}
