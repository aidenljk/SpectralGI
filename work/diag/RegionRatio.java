import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.Locale;

/**
 * Bias check between two raw beauty.exr renders of the same scene (ExrWriter layout): the image split into a grid of
 * regions, per region and channel the ratio of b's mean to a's mean, with the spread of the per-pixel differences as a
 * rough standard error (pixels of a region are not independent, so treat it as a lower bound).
 * java RegionRatio.java <w> <h> <a.exr> <b.exr> [grid=4]
 */
public final class RegionRatio {
    static float[][] read(Path exr, int w, int h) throws Exception {
        byte[] all = Files.readAllBytes(exr);
        long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        float[][] c = new float[3][w * h];
        for (int y = 0; y < h; ++y) {
            int base = (int) (first + y * rowBytes + 8);
            for (int x = 0; x < w; ++x) {
                c[2][y * w + x] = b.getFloat(base + 4 * x);          // B
                c[1][y * w + x] = b.getFloat(base + 4 * (w + x));    // G
                c[0][y * w + x] = b.getFloat(base + 4 * (2 * w + x)); // R
            }
        }
        return c;
    }
    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]), g = a.length > 4 ? Integer.parseInt(a[4]) : 4;
        float[][] A = read(Path.of(a[2]), w, h), B = read(Path.of(a[3]), w, h);
        double[] all = new double[6];
        for (int ry = 0; ry < g; ++ry) {
            StringBuilder line = new StringBuilder();
            for (int rx = 0; rx < g; ++rx) {
                double sa = 0, sb = 0, sd = 0, sd2 = 0; int n = 0;
                for (int y = ry * h / g; y < (ry + 1) * h / g; ++y) for (int x = rx * w / g; x < (rx + 1) * w / g; ++x) {
                    int i = y * w + x;
                    double la = .2126 * A[0][i] + .7152 * A[1][i] + .0722 * A[2][i], lb = .2126 * B[0][i] + .7152 * B[1][i] + .0722 * B[2][i];
                    sa += la; sb += lb; sd += lb - la; sd2 += (lb - la) * (lb - la); ++n;
                }
                double se = Math.sqrt(Math.max(0, sd2 / n - (sd / n) * (sd / n)) / n) / Math.max(1e-12, sa / n);
                line.append(String.format("%6.3f+-%.3f ", sb / Math.max(1e-12, sa), se));
            }
            System.out.println(line);
        }
        for (int i = 0; i < w * h; ++i) for (int c = 0; c < 3; ++c) { all[c] += A[c][i]; all[3 + c] += B[c][i]; }
        System.out.printf("whole image b/a: r %.4f g %.4f b %.4f%n", all[3] / all[0], all[4] / all[1], all[5] / all[2]);
    }
}
