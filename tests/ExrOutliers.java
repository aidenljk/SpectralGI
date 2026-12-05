import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;

/**
 * The pixels that dominate the relative MSE of a raw beauty.exr against a reference: coordinates (top row = 0), value,
 * reference, share of the total error. java ExrOutliers.java <w> <h> <reference.exr> <a.exr> [count]
 */
public final class ExrOutliers {
    static double[][] rgb(Path exr, int w, int h) throws Exception {
        byte[] all = Files.readAllBytes(exr);
        long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        double[][] c = new double[w * h][3];
        for (int y = 0; y < h; ++y) {
            int base = (int)(first + y * rowBytes + 8);
            for (int x = 0; x < w; ++x) {
                c[y * w + x][2] = b.getFloat(base + 4 * x); c[y * w + x][1] = b.getFloat(base + 4 * (w + x)); c[y * w + x][0] = b.getFloat(base + 4 * (2 * w + x));
            }
        }
        return c;
    }
    static double lum(double[] c) { return .2126 * c[0] + .7152 * c[1] + .0722 * c[2]; }
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]), n = a.length > 4 ? Integer.parseInt(a[4]) : 12;
        double[][] ref = rgb(Path.of(a[2]), w, h), x = rgb(Path.of(a[3]), w, h);
        double mean = 0; for (double[] c : ref) mean += lum(c); mean /= ref.length;
        double floor2 = Math.pow(.05 * mean, 2), total = 0;
        double[] e = new double[w * h];
        for (int i = 0; i < e.length; ++i) { double r = lum(ref[i]), v = lum(x[i]); e[i] = (v - r) * (v - r) / (r * r + floor2); total += e[i]; }
        Integer[] idx = new Integer[e.length]; for (int i = 0; i < idx.length; ++i) idx[i] = i;
        Arrays.sort(idx, (p, q) -> Double.compare(e[q], e[p]));
        System.out.printf("image mean %.4f, relMSE %.4f%n", mean, total / e.length);
        for (int k = 0; k < n; ++k) {
            int i = idx[k];
            System.out.printf("  x %3d y %3d  value %.4g (%.3g %.3g %.3g)  reference %.4g  share %.1f%%%n", i % w, h - 1 - i / w,
                    lum(x[i]), x[i][0], x[i][1], x[i][2], lum(ref[i]), 100 * e[i] / total);
        }
    }
}
