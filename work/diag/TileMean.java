import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;

/**
 * Mean RGB of a pixel rectangle in raw beauty.exr renders (ExrWriter layout: uncompressed float RGB scanlines at the
 * end of the file), one line per file. Rows as in the EXR (top down; the renderer's rows are flipped there).
 * java TileMean.java <w> <h> <x0> <y0> <x1> <y1> a.exr [b.exr ...]     (x1, y1 exclusive)
 * java TileMean.java <w> <h> tile <t> a.exr [b.exr ...]   (Adaptive 16x16 tile t in the renderer's numbering)
 */
public final class TileMean {
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        int x0, y0, x1, y1;
        if (a[2].equals("tile")) {
            int t = Integer.parseInt(a[3]), tilesX = (w + 15) / 16, ry = 16 * (t / tilesX);
            x0 = 16 * (t % tilesX); x1 = Math.min(w, x0 + 16);
            y0 = Math.max(0, h - Math.min(h, ry + 16)); y1 = h - ry;          // renderer rows ry..ry+15 -> EXR rows
        } else { x0 = Integer.parseInt(a[2]); y0 = Integer.parseInt(a[3]); x1 = Integer.parseInt(a[4]); y1 = Integer.parseInt(a[5]); }
        for (int f = a[2].equals("tile") ? 4 : 6; f < a.length; ++f) {
            byte[] all = Files.readAllBytes(Path.of(a[f]));
            long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
            ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
            double[] s = new double[3]; double mx = 0; int n = 0;
            for (int y = y0; y < y1; ++y) {
                long row = first + rowBytes * y + 8;
                for (int x = x0; x < x1; ++x) {
                    double l = 0;
                    for (int c = 0; c < 3; ++c) {      // channels stored as planes per scanline (B, G, R alphabetical)
                        float v = b.getFloat((int) (row + 4L * ((2 - c) * (long) w + x)));
                        s[c] += v; l += (c == 0 ? .2126 : c == 1 ? .7152 : .0722) * v;
                    }
                    mx = Math.max(mx, l); ++n;
                }
            }
            System.out.printf("%-60s mean %.4f %.4f %.4f  lum %.4f  max lum %.3f%n", a[f], s[0] / n, s[1] / n, s[2] / n,
                              (.2126 * s[0] + .7152 * s[1] + .0722 * s[2]) / n, mx);
        }
    }
}
