import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;

/**
 * Relative MSE of raw beauty.exr renders (ExrWriter layout) against a reference of the same size: luminance, per pixel
 * (a - r)^2 / (r^2 + (0.05 mean)^2), averaged; plus the ratio of the image means.
 * java ExrMse.java <w> <h> <reference.exr> <a.exr> [<b.exr> ...]
 */
public final class ExrMse {
    static double[] lum(Path exr, int w, int h) throws Exception {
        byte[] all = Files.readAllBytes(exr);
        long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        double[] l = new double[w * h];
        for (int y = 0; y < h; ++y) {
            int base = (int)(first + y * rowBytes + 8);
            for (int x = 0; x < w; ++x) {
                float bl = b.getFloat(base + 4 * x), g = b.getFloat(base + 4 * (w + x)), rd = b.getFloat(base + 4 * (2 * w + x));
                l[y * w + x] = .2126 * rd + .7152 * g + .0722 * bl;
            }
        }
        return l;
    }
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        double[] ref = lum(Path.of(a[2]), w, h);
        double mean = 0; for (double v : ref) mean += v; mean /= ref.length;
        double floor2 = Math.pow(.05 * mean, 2);
        for (int k = 3; k < a.length; ++k) {
            double[] x = lum(Path.of(a[k]), w, h);
            double e = 0, m = 0;
            for (int i = 0; i < x.length; ++i) { e += (x[i] - ref[i]) * (x[i] - ref[i]) / (ref[i] * ref[i] + floor2); m += x[i]; }
            double ec = 0; int flies = 0;
            for (int i = 0; i < x.length; ++i) {
                double r2 = (x[i] - ref[i]) * (x[i] - ref[i]) / (ref[i] * ref[i] + floor2);
                ec += Math.min(r2, 1.0); if (r2 > 9) ++flies;
            }
            System.out.printf("%-60s relMSE %.5f  clamped(1) %.5f  pixels off by >3x: %d  mean ratio %.4f%n", a[k], e / x.length, ec / x.length, flies, m / x.length / mean);
            if (Boolean.getBoolean("tiles")) {
                int tx = (w + 15) / 16, ty = (h + 15) / 16; double[] te = new double[tx * ty];
                for (int i = 0; i < x.length; ++i) { int px = i % w, py = i / w; te[(py / 16) * tx + px / 16] += (x[i] - ref[i]) * (x[i] - ref[i]) / (ref[i] * ref[i] + floor2) / x.length; }
                double[] sorted = te.clone(); java.util.Arrays.sort(sorted);
                double top = 0; for (int i = sorted.length - 1; i >= sorted.length - 20; --i) top += sorted[i];
                System.out.printf("   share of the error in the worst 20 of %d tiles: %.1f%%%n", te.length, 100 * top / Math.max(1e-30, e / x.length));
                StringBuilder sb = new StringBuilder();
                for (int r = 0; r < ty; ++r) { sb.append("   "); for (int c = 0; c < tx; ++c) { double v = te[r * tx + c] / (e / x.length) * te.length; sb.append(v > 10 ? "#" : v > 3 ? "+" : v > 1 ? "." : " "); } sb.append("\n"); }
                System.out.print(sb);
            }
        }
    }
}
