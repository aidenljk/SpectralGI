import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * Two frames side by side, cropped and enlarged, plus their amplified difference (|a-b| x gain) - to look at what changes.
 * java PairCrop.java a.png b.png out.png x0 y0 w h [scale=2] [gain=8]
 */
public final class PairCrop {
    public static void main(String[] a) throws Exception {
        BufferedImage p = ImageIO.read(new File(a[0])), q = ImageIO.read(new File(a[1]));
        int x0 = Integer.parseInt(a[3]), y0 = Integer.parseInt(a[4]), w = Integer.parseInt(a[5]), h = Integer.parseInt(a[6]);
        int s = a.length > 7 ? Integer.parseInt(a[7]) : 2, g = a.length > 8 ? Integer.parseInt(a[8]) : 8;
        BufferedImage out = new BufferedImage(3 * w * s, h * s, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h * s; ++y) for (int x = 0; x < w * s; ++x) {
            int c1 = p.getRGB(x0 + x / s, y0 + y / s), c2 = q.getRGB(x0 + x / s, y0 + y / s);
            out.setRGB(x, y, c1); out.setRGB(w * s + x, y, c2);
            int d = 0;
            for (int k = 0; k < 24; k += 8) d |= Math.min(255, g * Math.abs(((c1 >> k) & 255) - ((c2 >> k) & 255))) << k;
            out.setRGB(2 * w * s + x, y, d);
        }
        ImageIO.write(out, "png", new File(a[2]));
    }
}
