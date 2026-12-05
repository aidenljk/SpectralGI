import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/** Mean luminance of two screenshots and of their difference on an 8 x 5 grid (sRGB 0..255). */
public final class ImageDiff {
    public static void main(String[] a) throws Exception {
        BufferedImage x = ImageIO.read(new File(a[0])), y = ImageIO.read(new File(a[1]));
        int w = x.getWidth(), h = x.getHeight(), gx = 8, gy = 5;
        double[][] d = new double[gy][gx]; double sx = 0, sy = 0;
        for (int j = 0; j < h; ++j) for (int i = 0; i < w; ++i) {
            double lx = lum(x.getRGB(i, j)), ly = lum(y.getRGB(i, j));
            sx += lx; sy += ly; d[j * gy / h][i * gx / w] += lx - ly;
        }
        System.out.printf("mean %.2f vs %.2f%n", sx / (w * h), sy / (w * h));
        for (int j = 0; j < gy; ++j) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < gx; ++i) b.append(String.format("%7.2f", d[j][i] / (w * h / (double)(gx * gy))));
            System.out.println(b);
        }
    }
    static double lum(int c) { return .2126 * ((c >> 16) & 255) + .7152 * ((c >> 8) & 255) + .0722 * (c & 255); }
}
