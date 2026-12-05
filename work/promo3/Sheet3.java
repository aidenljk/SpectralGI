import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/** Side-by-side comparison: java Sheet3.java <out.png> <title> <img> <label> [<img> <label> ...] (missing images are skipped). */
public final class Sheet3 {
    public static void main(String[] a) throws Exception {
        java.util.List<BufferedImage> imgs = new java.util.ArrayList<>();
        java.util.List<String> labels = new java.util.ArrayList<>();
        for (int i = 2; i + 1 < a.length; i += 2) {
            File f = new File(a[i]);
            if (!f.isFile()) continue;
            imgs.add(ImageIO.read(f)); labels.add(a[i + 1]);
        }
        if (imgs.isEmpty()) { System.out.println("no images for " + a[0]); return; }
        int w = imgs.get(0).getWidth(), h = imgs.get(0).getHeight(), gap = 8, top = 44;
        BufferedImage out = new BufferedImage(imgs.size() * w + (imgs.size() - 1) * gap, h + top, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(18, 18, 20)); g.fillRect(0, 0, out.getWidth(), out.getHeight());
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 22));
        for (int i = 0; i < imgs.size(); ++i) {
            int x = i * (w + gap);
            g.drawImage(imgs.get(i), x, top, w, h, null);
            g.setColor(Color.WHITE);
            g.drawString(a[1] + "  ·  " + labels.get(i), x + 14, 30);
        }
        g.dispose();
        ImageIO.write(out, "png", new File(a[0]));
        System.out.println("wrote " + a[0] + " " + out.getWidth() + "x" + out.getHeight());
    }
}
