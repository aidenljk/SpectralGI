import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;

/**
 * High-frequency energy per raw cinema frame (noise proxy): mean |Y - mean of the 4 neighbours| / mean Y over the image.
 * java FrameNoise.java <render dir> <w> <h> <first> <last>
 */
public final class FrameNoise {
    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]);
        int w = Integer.parseInt(a[1]), h = Integer.parseInt(a[2]), first = Integer.parseInt(a[3]), last = Integer.parseInt(a[4]);
        for (int f = first; f <= last; ++f) {
            Path p = dir.resolve(String.format("frame-%05d.exr", f));
            if (!Files.exists(p)) break;
            byte[] all = Files.readAllBytes(p);
            long rowBytes = 8L + 12L * w, start = all.length - rowBytes * h;
            ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
            float[] y = new float[w * h];
            for (int j = 0; j < h; ++j) {
                int base = (int)(start + j * rowBytes + 8);
                for (int i = 0; i < w; ++i)
                    y[j * w + i] = .0722f * b.getFloat(base + 4 * i) + .7152f * b.getFloat(base + 4 * (w + i)) + .2126f * b.getFloat(base + 4 * (2 * w + i));
            }
            double hf = 0, mean = 0; int n = 0;
            for (int j = 1; j < h - 1; ++j) for (int i = 1; i < w - 1; ++i) {
                int c = j * w + i;
                double v = y[c], nb = .25 * (y[c - 1] + y[c + 1] + y[c - w] + y[c + w]);
                hf += Math.min(Math.abs(v - nb), 10 * Math.max(nb, 1e-3)); mean += v; ++n;
            }
            System.out.printf("frame %3d  hf/mean %.5f%s%n", f, hf / mean, f % 24 == 0 ? "   <- re-decide (warm mode 2)" : "");
        }
    }
}
