import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Arrays;
import java.util.Locale;
import javax.imageio.ImageIO;

/**
 * Temporal instability of a still view from consecutive screenshots (burst-NNN.png): per pixel the standard deviation of
 * the luminance over the frames (0..255), written as a heat map (log scale) next to the mean frame, and summarised per
 * region of a grid (mean std). A still camera should give ~0 outside animated surfaces (water, fire, particles).
 * java TemporalStd.java <dir> <out.png> [grid=8]
 */
public final class TemporalStd {
    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        File[] files = new File(a[0]).listFiles((d, n) -> n.startsWith("burst-") && n.endsWith(".png"));
        Arrays.sort(files);
        BufferedImage first = ImageIO.read(files[0]);
        int w = first.getWidth(), h = first.getHeight(), g = a.length > 2 ? Integer.parseInt(a[2]) : 8;
        double[] s1 = new double[w * h], s2 = new double[w * h];
        for (File f : files) {
            BufferedImage im = ImageIO.read(f);
            for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
                int c = im.getRGB(x, y);
                double l = .2126 * ((c >> 16) & 255) + .7152 * ((c >> 8) & 255) + .0722 * (c & 255);
                s1[y * w + x] += l; s2[y * w + x] += l * l;
            }
        }
        int n = files.length;
        BufferedImage out = new BufferedImage(w / 2 * 2, h / 2, BufferedImage.TYPE_INT_RGB);
        double[][] reg = new double[g][g]; int[][] cnt = new int[g][g];
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            int i = y * w + x;
            double m = s1[i] / n, sd = Math.sqrt(Math.max(0, s2[i] / n - m * m));
            reg[y * g / h][x * g / w] += sd; cnt[y * g / h][x * g / w]++;
            if ((x & 1) == 0 && (y & 1) == 0 && y / 2 < h / 2) {
                int mv = (int) Math.min(255, m);
                out.setRGB(x / 2, y / 2, (mv << 16) | (mv << 8) | mv);
                int hv = (int) Math.max(0, Math.min(255, 255 * Math.log10(1 + sd) / Math.log10(65)));
                out.setRGB(w / 2 + x / 2 >= out.getWidth() ? out.getWidth() - 1 : w / 2 + x / 2, y / 2, (hv << 16) | ((hv / 3) << 8));
            }
        }
        ImageIO.write(out, "png", new File(a[1]));
        StringBuilder sb = new StringBuilder();
        double all = 0;
        for (int r = 0; r < g; ++r) { for (int c = 0; c < g; ++c) { double v = reg[r][c] / cnt[r][c]; all += v; sb.append(String.format("%6.2f", v)); } sb.append('\n'); }
        System.out.print(sb);
        System.out.printf("mean temporal std %.3f over %d frames%n", all / (g * g), n);
    }
}
