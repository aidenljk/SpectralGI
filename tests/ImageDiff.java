import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Arrays;
import java.util.Locale;
import javax.imageio.ImageIO;

/** Compare final, displayed RGB values (0..255). Box-average the larger image
 * when comparing a reconstruction with a lower-resolution film. The signed
 * luma grid keeps its original first-minus-second convention. */
public final class ImageDiff {
    private static void pixel(BufferedImage image, int x, int y, int scale, double[] rgb) {
        Arrays.fill(rgb, 0);
        for (int j = 0; j < scale; ++j) for (int i = 0; i < scale; ++i) {
            int sample = image.getRGB(x * scale + i, y * scale + j);
            rgb[0] += (sample >>> 16) & 255;
            rgb[1] += (sample >>> 8) & 255;
            rgb[2] += sample & 255;
        }
        for (int k = 0; k < 3; k++) rgb[k] /= (double)scale * scale;
    }

    static double compare(BufferedImage x, BufferedImage y) {
        if (x == null || y == null) throw new IllegalArgumentException("Expected two readable images");
        int w = Math.min(x.getWidth(), y.getWidth()), h = Math.min(x.getHeight(), y.getHeight());
        int xs = x.getWidth() / w, ys = y.getWidth() / w;
        if (x.getWidth() != w*xs || x.getHeight() != h*xs ||
            y.getWidth() != w*ys || y.getHeight() != h*ys)
            throw new IllegalArgumentException("Image sizes must match up to an integer scale");
        int gx = Math.min(8, w), gy = Math.min(5, h);
        double[][] delta = new double[gy][gx];
        int[][] count = new int[gy][gx];
        double[] a = new double[3], b = new double[3], bias = new double[3];
        double sx = 0, sy = 0, abs = 0, squared = 0;
        for (int j = 0; j < h; ++j) for (int i = 0; i < w; ++i) {
            pixel(x, i, j, xs, a);
            pixel(y, i, j, ys, b);
            double lx = lum(a), ly = lum(b);
            sx += lx;
            sy += ly;
            delta[j * gy / h][i * gx / w] += lx - ly;
            count[j * gy / h][i * gx / w]++;
            for (int k = 0; k < 3; k++) {
                double d = b[k] - a[k];
                bias[k] += d;
                abs += Math.abs(d);
                squared += d * d;
            }
        }
        double n = (double)w*h;
        System.out.printf(Locale.ROOT, "mean %.2f vs %.2f%n", sx / n, sy / n);
        for (int j = 0; j < gy; ++j) {
            for (int i = 0; i < gx; ++i)
                System.out.printf(Locale.ROOT, "%7.2f", delta[j][i] / count[j][i]);
            System.out.println();
        }
        double mae = abs / (3*n);
        System.out.printf(Locale.ROOT, "%dx%d RGB MAE %.4f RMS %.4f bias (second - first) %.4f %.4f %.4f%n",
                w, h, mae, Math.sqrt(squared / (3*n)), bias[0]/n, bias[1]/n, bias[2]/n);
        return mae;
    }

    private static double lum(double[] rgb) {
        return .2126 * rgb[0] + .7152 * rgb[1] + .0722 * rgb[2];
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("ImageDiff reference.png result.png");
        double mae = compare(ImageIO.read(new File(args[0])), ImageIO.read(new File(args[1])));
        if (!(mae <= Double.parseDouble(System.getProperty("maxMae", "Infinity"))))
            throw new AssertionError("Image error above tolerance");
    }
}
