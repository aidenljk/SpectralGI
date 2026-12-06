import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/** Contact sheet: java Sheet.java <out.png> <png>... (one row, labelled with the file names) */
public final class Sheet {
    public static void main(String[] a) throws Exception {
        BufferedImage[] im = new BufferedImage[a.length - 1];
        int w = 0, h = 0;
        for (int i = 1; i < a.length; ++i) {
            File f = new File(a[i]);
            if (!f.exists()) continue;
            im[i - 1] = ImageIO.read(f);
            w += im[i - 1].getWidth() + 4; h = Math.max(h, im[i - 1].getHeight());
        }
        if (w == 0) return;
        BufferedImage out = new BufferedImage(w, h + 18, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(Color.DARK_GRAY); g.fillRect(0, 0, out.getWidth(), out.getHeight());
        int x = 0;
        for (int i = 0; i < im.length; ++i) {
            if (im[i] == null) continue;
            g.drawImage(im[i], x, 18, null);
            g.setColor(Color.WHITE); g.drawString(new File(a[i + 1]).getName(), x + 4, 13);
            x += im[i].getWidth() + 4;
        }
        ImageIO.write(out, "png", new File(a[0]));
    }
}
