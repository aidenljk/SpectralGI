import java.awt.image.BufferedImage;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

public class AlphaReport {
    public static void main(String[] a) throws Exception {
        String[] names = {"glass","white_stained_glass","red_stained_glass","tinted_glass","glass_pane_top","ice","frosted_ice_0","slime_block","honey_block_side","honey_block_top"};
        String[] labels = {"0","1-63","64-127","128-191","192-254","255"};
        try (ZipFile zip = new ZipFile(a[0])) {
            for (String n : names) {
                var e = zip.getEntry("assets/minecraft/textures/block/" + n + ".png");
                if (e == null) { System.out.println(n + ": MISSING"); continue; }
                BufferedImage img = ImageIO.read(zip.getInputStream(e));
                long[] c = new long[6]; double[][] s = new double[6][3];
                for (int y = 0; y < img.getHeight(); y++) for (int x = 0; x < img.getWidth(); x++) {
                    int p = img.getRGB(x, y), al = p >>> 24;
                    int b = al == 0 ? 0 : al < 64 ? 1 : al < 128 ? 2 : al < 192 ? 3 : al < 255 ? 4 : 5;
                    c[b]++; s[b][0] += p >> 16 & 255; s[b][1] += p >> 8 & 255; s[b][2] += p & 255;
                }
                StringBuilder sb = new StringBuilder(String.format("%-20s %dx%d type=%d |", n, img.getWidth(), img.getHeight(), img.getType()));
                for (int i = 0; i < 6; i++) if (c[i] > 0) sb.append(String.format(" a%s:%d rgb(%.0f,%.0f,%.0f)", labels[i], c[i], s[i][0]/c[i], s[i][1]/c[i], s[i][2]/c[i]));
                java.util.TreeMap<Integer,Integer> d = new java.util.TreeMap<>(); for (int y = 0; y < img.getHeight(); y++) for (int x = 0; x < img.getWidth(); x++) d.merge(img.getRGB(x,y)>>>24, 1, Integer::sum); System.out.println(sb + " | alphas " + d);
            }
        }
    }
}

