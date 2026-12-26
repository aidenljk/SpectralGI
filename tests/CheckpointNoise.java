import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.zip.GZIPInputStream;

/**
 * Where the noise of a paused / running photo job comes from: reads renders/<id>/checkpoint.bin (RenderCheckpoint:
 * sums r,g,b,n and squares r^2,g^2,b^2,n, native float order, rows bottom first) and prints the noise statistics, the
 * share of pixels per relative-error class, a coarse map of the pixels with relative error > 1, and for those pixels
 * how much of their second moment one sample would need to hold (largest-sample estimate sqrt(S2) / (n mean)).
 * java CheckpointNoise.java <checkpoint.bin> <w> <h>
 */
public final class CheckpointNoise {
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[1]), h = Integer.parseInt(a[2]);
        float[] sum = new float[4 * w * h], sq = new float[4 * w * h];
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(Path.of(a[0])), 1 << 16)))) {
            in.readInt(); int version = in.readInt(); in.readUTF();
            int pass = in.readInt(), iteration = in.readInt(); double seconds = in.readDouble();
            if (version >= 2) in.readInt();
            if (version >= 3) { in.readInt(); in.readInt(); }
            System.out.printf("pass %d iteration %d seconds %.0f%n", pass, iteration, seconds);
            for (float[] dst : new float[][]{sum, sq}) {
                byte[] b = new byte[w * h * 16]; in.readFully(b);
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(dst);
            }
        }
        double[] Y = {.2126, .7152, .0722};
        double avg = 0; int cnt = 0;
        for (int i = 0; i < w * h; ++i) { double c = sum[4 * i + 3]; if (c > 0) { double y = 0; for (int k = 0; k < 3; ++k) y += Y[k] * sum[4 * i + k] / c; avg += y; ++cnt; } }
        avg /= Math.max(1, cnt);
        double floor = .02 * avg;
        int[] cls = new int[6]; double[] rel = new double[w * h];
        int GX = 64, GY = 24; int[][] hi = new int[GY][GX], all = new int[GY][GX];
        double nMinHi = 1e30, nMaxHi = 0, nSumHi = 0, domSum = 0; int hiCount = 0;
        double nSumAll = 0;
        for (int i = 0; i < w * h; ++i) {
            double c = sum[4 * i + 3], n = sq[4 * i + 3];
            nSumAll += n;
            double var = 0, y = 0, s2 = 0;
            for (int k = 0; k < 3; ++k) { double m = sum[4 * i + k] / c; var += Y[k] * Math.max(0, sq[4 * i + k] / n - m * m) / (n - 1); y += Y[k] * m; s2 += Y[k] * sq[4 * i + k]; }
            double r = Math.sqrt(var) / Math.max(Math.abs(y), floor);
            if (!(n >= 2) || !(c > 0) || !Double.isFinite(r)) r = 10;
            rel[i] = r;
            cls[r < .1 ? 0 : r < .3 ? 1 : r < 1 ? 2 : r < 3 ? 3 : r < 10 ? 4 : 5]++;
            int row = h - 1 - i / w, col = i % w, gy = row * GY / h, gx = col * GX / w;
            all[gy][gx]++;
            if (r > 1) {
                hi[gy][gx]++; ++hiCount; nSumHi += n; nMinHi = Math.min(nMinHi, n); nMaxHi = Math.max(nMaxHi, n);
                domSum += Math.sqrt(Math.max(0, s2)) / Math.max(1e-30, Math.abs(y) * n);   // one sample holding all of S2, in units of the sum
            }
        }
        double relMse = 0, mape = 0, varSum = 0; int valid = 0; double maxV = 0; int maxAt = -1;
        for (int i = 0; i < w * h; ++i) {
            double c = sum[4 * i + 3], n = sq[4 * i + 3];
            if (n < 2 || !(c > 0)) continue;
            double var = 0, y = 0;
            for (int k = 0; k < 3; ++k) { double m = sum[4 * i + k] / c; var += Y[k] * Math.max(0, sq[4 * i + k] / n - m * m) / (n - 1); y += Y[k] * m; }
            if (!Double.isFinite(var)) continue;
            relMse += var / (y * y + floor * floor); mape += Math.sqrt(2 / Math.PI) * Math.sqrt(var) / Math.max(Math.abs(y), floor); varSum += var; ++valid;
            if (var > maxV) { maxV = var; maxAt = i; }
        }
        System.out.printf("relMSE %.4g  MAPE %.4f  RMSE %.4f (sqrt(mean V)/average); largest V %.4g at x %d y %d holds %.1f%% of sum V%n",
                relMse / valid, mape / valid, Math.sqrt(varSum / valid) / avg, maxV, maxAt % w, h - 1 - maxAt / w, 100 * maxV / varSum);
        double[] vs = new double[valid]; int vi = 0;
        for (int i = 0; i < w * h; ++i) { double c = sum[4 * i + 3], n = sq[4 * i + 3]; if (n < 2 || !(c > 0)) continue; double var = 0;
            for (int k = 0; k < 3; ++k) { double m = sum[4 * i + k] / c; var += Y[k] * Math.max(0, sq[4 * i + k] / n - m * m) / (n - 1); } if (Double.isFinite(var) && vi < valid) vs[vi++] = var; }
        java.util.Arrays.sort(vs, 0, vi); double top = 0; for (int i = vi - 1; i >= Math.max(0, vi - 100); --i) top += vs[i];
        System.out.printf("the 100 largest-variance pixels hold %.1f%% of sum V (RMSE without them %.4f)%n", 100 * top / varSum, Math.sqrt((varSum - top) / valid) / avg);
        double[] sorted = rel.clone(); java.util.Arrays.sort(sorted);
        System.out.printf("image average %.4f, mean samples per pixel %.0f%n", avg, nSumAll / (w * h));
        System.out.printf("rel. error p50 %.3f p90 %.3f p95 %.3f p99 %.3f p99.5 %.3f -> noise %.3f%n", sorted[w * h / 2], sorted[(int)(.9 * w * h)],
                sorted[(int)(.95 * w * h)], sorted[(int)(.99 * w * h)], sorted[(int)(.995 * w * h)], Math.max(sorted[(int)(.95 * w * h)], sorted[(int)(.995 * w * h)] / 4));
        String[] names = {"<0.1", "0.1-0.3", "0.3-1", "1-3", "3-10", ">=10/invalid"};
        for (int k = 0; k < 6; ++k) System.out.printf("  %-12s %6.2f%%%n", names[k], 100.0 * cls[k] / (w * h));
        if (hiCount > 0) System.out.printf("pixels with rel > 1: %d, samples min %.0f mean %.0f max %.0f; one sample would hold %.1f x the pixel's whole sum (mean)%n",
                hiCount, nMinHi, nSumHi / hiCount, nMaxHi, domSum / hiCount);
        System.out.println("map of pixels with rel > 1 (top row first; ' ' 0%, . <5%, + <25%, # >=25%):");
        for (int y = 0; y < GY; ++y) {
            StringBuilder b = new StringBuilder("  ");
            for (int x = 0; x < GX; ++x) { double f = all[y][x] > 0 ? (double)hi[y][x] / all[y][x] : 0; b.append(f == 0 ? ' ' : f < .05 ? '.' : f < .25 ? '+' : '#'); }
            System.out.println(b);
        }
    }
}
