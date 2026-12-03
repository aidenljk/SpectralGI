import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.Arrays;

/**
 * Reference-free error of a render from two runs with different seeds (raw beauty.exr, ExrWriter layout):
 * per pixel V = (X1 - X2)^2 / 2 (the variance of ONE run, every correlation inside a run included), relative to
 * mean^2 + (2% of the image mean)^2. Prints relMSE, clamped relMSE (per pixel <= 1), median, MAPE ~ mean sqrt(2/pi V)/m,
 * the share of the error in the worst 0.1% / 1% of pixels (heavy tail), and the ratio of the two image means.
 * Per channel too (chromatic noise: colour error that luminance hides).
 * java TwinExr.java <w> <h> <a.exr> <b.exr> [label]   [-Dmask=x0,y0,x1,y1 as fractions]
 */
public final class TwinExr {
    static float[] rgb(Path exr, int w, int h) throws Exception {
        byte[] all = Files.readAllBytes(exr);
        long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        float[] c = new float[3 * w * h];
        for (int y = 0; y < h; ++y) {
            int base = (int)(first + y * rowBytes + 8);
            for (int x = 0; x < w; ++x) {
                c[3 * (y * w + x) + 2] = b.getFloat(base + 4 * x);
                c[3 * (y * w + x) + 1] = b.getFloat(base + 4 * (w + x));
                c[3 * (y * w + x)] = b.getFloat(base + 4 * (2 * w + x));
            }
        }
        return c;
    }
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        float[] x1 = rgb(Path.of(a[2]), w, h), x2 = rgb(Path.of(a[3]), w, h);
        String label = a.length > 4 ? a[4] : a[2];
        int px0 = 0, py0 = 0, px1 = w, py1 = h;
        String mask = System.getProperty("mask");
        if (mask != null) {
            String[] m = mask.split(",");
            px0 = (int)(Double.parseDouble(m[0]) * w); py0 = (int)(Double.parseDouble(m[1]) * h);
            px1 = (int)(Double.parseDouble(m[2]) * w); py1 = (int)(Double.parseDouble(m[3]) * h);
        }
        double[] Y = {.2126, .7152, .0722};
        double mean = 0, m1 = 0, m2 = 0; int n = 0;
        for (int y = py0; y < py1; ++y) for (int x = px0; x < px1; ++x, ++n) {
            int i = y * w + x;
            for (int k = 0; k < 3; ++k) { mean += Y[k] * .5 * (x1[3 * i + k] + x2[3 * i + k]); m1 += Y[k] * x1[3 * i + k]; m2 += Y[k] * x2[3 * i + k]; }
        }
        mean /= n;
        double floor2 = Math.pow(.02 * mean, 2);
        double[] e = new double[n]; double rel = 0, relC = 0, mape = 0; double[] chan = new double[3];
        int j = 0;
        for (int y = py0; y < py1; ++y) for (int x = px0; x < px1; ++x, ++j) {
            int i = y * w + x; double lum = 0, v = 0;
            for (int k = 0; k < 3; ++k) {
                double m = .5 * (x1[3 * i + k] + x2[3 * i + k]), d = x1[3 * i + k] - x2[3 * i + k];
                lum += Y[k] * m; v += Y[k] * d * d * .5;
                chan[k] += d * d * .5 / (m * m + floor2);
            }
            double r = v / (lum * lum + floor2);
            e[j] = r; rel += r; relC += Math.min(r, 1.0); mape += Math.sqrt(2 / Math.PI * v) / Math.sqrt(lum * lum + floor2);
        }
        double[] s = e.clone(); Arrays.sort(s);
        double top01 = 0, top1 = 0;
        for (int i = s.length - 1; i >= 0 && i >= s.length - Math.max(1, s.length / 1000); --i) top01 += s[i];
        for (int i = s.length - 1; i >= 0 && i >= s.length - Math.max(1, s.length / 100); --i) top1 += s[i];
        String map = System.getProperty("map");
        if (map != null) {   // heat map of the per-pixel relative error (log scale), red channel in R, luminance in G
            java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(px1 - px0, py1 - py0, java.awt.image.BufferedImage.TYPE_INT_RGB);
            int q = 0;
            for (int y = py0; y < py1; ++y) for (int x = px0; x < px1; ++x, ++q) {
                int i = y * w + x;
                double mr = .5 * (x1[3 * i] + x2[3 * i]), dr = x1[3 * i] - x2[3 * i];
                double rr = dr * dr * .5 / (mr * mr + floor2);
                int R = (int)Math.max(0, Math.min(255, 255 * (Math.log10(Math.max(rr, 1e-5)) + 5) / 6));
                int G = (int)Math.max(0, Math.min(255, 255 * (Math.log10(Math.max(e[q], 1e-5)) + 5) / 6));
                im.setRGB(x - px0, y - py0, (R << 16) | (G << 8));
            }
            javax.imageio.ImageIO.write(im, "png", new java.io.File(map));
        }
        String top = System.getProperty("top");
        if (top != null) {   // the image (mean of both, tone-mapped) with the worst 0.1% pixels marked magenta
            double cut = s[Math.max(0, s.length - Math.max(1, s.length / 1000))];
            java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(px1 - px0, py1 - py0, java.awt.image.BufferedImage.TYPE_INT_RGB);
            int q = 0;
            for (int y = py0; y < py1; ++y) for (int x = px0; x < px1; ++x, ++q) {
                int i = y * w + x; int rgb = 0;
                for (int k = 0; k < 3; ++k) {
                    double m = .5 * (x1[3 * i + k] + x2[3 * i + k]) / Math.max(1e-9, mean) * .18;
                    int c = (int)Math.max(0, Math.min(255, 255 * Math.pow(m / (1 + m), 1 / 2.2)));
                    rgb |= c << (16 - 8 * k);
                }
                if (e[q] >= cut) rgb = 0xff00ff;
                im.setRGB(x - px0, y - py0, rgb);
            }
            javax.imageio.ImageIO.write(im, "png", new java.io.File(top));
            // list the worst pixels: position, the two runs' luminance, the mean
            java.util.List<int[]> worst = new java.util.ArrayList<>();
            q = 0;
            for (int y = py0; y < py1; ++y) for (int x = px0; x < px1; ++x, ++q) if (e[q] >= s[s.length - 12]) worst.add(new int[]{x, y});
            for (int[] p : worst) {
                int i = p[1] * w + p[0];
                double l1 = 0, l2 = 0;
                for (int k = 0; k < 3; ++k) { l1 += Y[k] * x1[3 * i + k]; l2 += Y[k] * x2[3 * i + k]; }
                System.out.printf(java.util.Locale.ROOT, "   worst pixel %4d %4d: run1 %.4g run2 %.4g (image mean %.4g)%n", p[0], p[1], l1, l2, mean);
            }
        }
        System.out.printf(java.util.Locale.ROOT, "%-28s twin relMSE %.5f  clamped %.5f  median %.6f  MAPE %.4f  tail 0.1%% %.0f%% 1%% %.0f%%  rgb rel %.4f %.4f %.4f  means %.4f%n",
                label, rel / n, relC / n, s[n / 2], mape / n, 100 * top01 / rel, 100 * top1 / rel, chan[0] / n, chan[1] / n, chan[2] / n, m1 / Math.max(1e-30, m2));
    }
}
