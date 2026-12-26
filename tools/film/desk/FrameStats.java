package dev.spectralgi.desk;

import dev.spectralgi.FilmImage;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferByte;
import java.awt.image.IndexColorModel;

/** Diagnostics on the linear source, before display processing. Coordinates follow the exported PNG. */
record FrameStats(int[] bins, int pixels, int negative, double mean, double peak) {
    static final int RANGE = 32, PER_STOP = 4;
    private static final double SCALE = PER_STOP / Math.log(2);

    record Sample(int x, int y, int count, double red, double green, double blue) {}
    record Match(int changed, int pixels, long absolute, int maximum) {
        double mae() { return absolute / (3. * pixels); }
    }

    static FrameStats of(FilmImage film) {
        if (film.channels() != 3) throw new IllegalArgumentException("RGB film required");
        float[] data = film.pixels();
        int[] bins = new int[2 * RANGE * PER_STOP];
        int negative = 0;
        double sum = 0, peak = -Double.MAX_VALUE;
        for (int i = 0; i < data.length; i += 3) {
            float r = data[i], g = data[i + 1], b = data[i + 2];
            double y = .2126 * r + .7152 * g + .0722 * b;
            if (!Double.isFinite(y)) throw new IllegalArgumentException("Non-finite film sample");
            if (r < 0 || g < 0 || b < 0) ++negative;
            sum += y;
            peak = Math.max(peak, y);
            int bin = y <= 0 ? 0 : (int)Math.floor(Math.log(y) * SCALE) + RANGE * PER_STOP;
            ++bins[Math.clamp(bin, 0, bins.length - 1)];
        }
        int count = data.length / 3;
        return new FrameStats(bins, count, negative, sum / count, peak);
    }

    static Sample sample(FilmImage image, int x, int y, int radius) {
        int w = image.width(), h = image.height();
        if (image.channels() != 3 || radius < 0 || radius > 128 || x < 0 || x >= w || y < 0 || y >= h)
            throw new IllegalArgumentException("Invalid film sample region");
        int count = 0;
        double red = 0, green = 0, blue = 0;
        float[] a = image.pixels();
        for (int row = Math.max(y - radius, 0); row <= Math.min(y + radius, h - 1); ++row) {
            for (int col = Math.max(x - radius, 0); col <= Math.min(x + radius, w - 1); ++col) {
                int p = 3 * ((h - 1 - row) * w + col);
                red += a[p];
                green += a[p + 1];
                blue += a[p + 2];
                ++count;
            }
        }
        return new Sample(x, y, count, red / count, green / count, blue / count);
    }

    record Display(Match match, BufferedImage limits, int saturated, int black) {}

    static Match compare(BufferedImage a, BufferedImage b) {
        return inspect(a,b,false).match();
    }

    /** Display codes are not a measure of lost scene radiance. Mark
     * channel endpoints only, including when no reference is available. */
    static Display inspect(BufferedImage a, BufferedImage b, boolean mask) {
        int w = b.getWidth(), h = b.getHeight();
        if (a != null && (a.getWidth() != w || a.getHeight() != h))
            throw new IllegalArgumentException("Image sizes differ");
        BufferedImage limits = null;
        byte[] index = null;
        int saturated = 0, black = 0;
        if (mask) {
            int[] palette = {0, 0xf4ff477a, 0xf44198ff};
            var colors = new IndexColorModel(8,palette.length,palette,0,true,0,DataBuffer.TYPE_BYTE);
            limits = new BufferedImage(w,h,BufferedImage.TYPE_BYTE_INDEXED,colors);
            index = ((DataBufferByte)limits.getRaster().getDataBuffer()).getData();
        }
        int[] row = new int[w], other = new int[w];
        long total = 0;
        int maximum = 0, changed = 0;
        for (int y = 0; y < h; ++y) {
            if (a != null) a.getRGB(0, y, w, 1, row, 0, w);
            b.getRGB(0, y, w, 1, other, 0, w);
            for (int x = 0; x < w; ++x) {
                if (index != null) {
                    int code = other[x] & 0xffffff;
                    if ((code >> 16) == 255 || (code & 0xff00) == 0xff00 || (code & 255) == 255) {
                        index[y*w+x] = 1;
                        ++saturated;
                    } else if (code == 0) {
                        index[y*w+x] = 2;
                        ++black;
                    }
                }
                if (a == null || ((row[x] ^ other[x]) & 0xffffff) == 0) continue;
                ++changed;
                for (int shift = 0; shift < 24; shift += 8) {
                    int d = Math.abs(((row[x] >> shift) & 255) - ((other[x] >> shift) & 255));
                    maximum = Math.max(maximum, d);
                    total += d;
                }
            }
        }
        Match match = a == null ? null : new Match(changed, w * h, total, maximum);
        return new Display(match,limits,saturated,black);
    }
}
