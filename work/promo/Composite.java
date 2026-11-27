import java.awt.*;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * "RTX OFF | RTX ON" split image: java Composite.java <off.png> <on.png> <out.png> [offLabel] [onLabel] [caption]
 * Both images are scaled to the ON image's size; the divider is slanted (top at 56%, bottom at 44% of the width).
 */
public final class Composite {
    public static void main(String[] a) throws Exception {
        BufferedImage off = ImageIO.read(new File(a[0])), on = ImageIO.read(new File(a[1]));
        int w = on.getWidth(), h = on.getHeight();
        String offLabel = a.length > 3 ? a[3] : "RTX OFF", onLabel = a.length > 4 ? a[4] : "RTX ON", caption = a.length > 5 ? a[5] : "";
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(on, 0, 0, w, h, null);
        double top = .56 * w, bottom = .44 * w;
        Path2D left = new Path2D.Double();
        left.moveTo(0, 0); left.lineTo(top, 0); left.lineTo(bottom, h); left.lineTo(0, h); left.closePath();
        Shape keep = g.getClip();
        g.setClip(left);
        g.drawImage(off, 0, 0, w, h, null);
        g.setClip(keep);
        g.setStroke(new BasicStroke(Math.max(3f, w / 320f)));
        g.setColor(new Color(255, 255, 255, 230));
        g.draw(new java.awt.geom.Line2D.Double(top, 0, bottom, h));
        int size = Math.max(18, h / 16);
        Font font = new Font("Arial", Font.BOLD | Font.ITALIC, size);
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        int margin = size / 2, base = h - margin;
        label(g, offLabel, margin, base, new Color(235, 235, 235));
        label(g, onLabel, w - margin - fm.stringWidth(onLabel), base, new Color(118, 185, 0));
        if (!caption.isEmpty()) {
            g.setFont(new Font("Arial", Font.PLAIN, Math.max(11, h / 48)));
            FontMetrics cm = g.getFontMetrics();
            label(g, caption, w - margin - cm.stringWidth(caption), margin + cm.getAscent(), new Color(230, 230, 230));
        }
        g.dispose();
        ImageIO.write(out, "png", new File(a[2]));
        System.out.println("wrote " + a[2] + " " + w + "x" + h);
    }
    static void label(Graphics2D g, String text, int x, int y, Color c) {
        g.setColor(new Color(0, 0, 0, 170));
        for (int dx = -2; dx <= 2; ++dx) for (int dy = -2; dy <= 3; ++dy) g.drawString(text, x + dx, y + dy);
        g.setColor(c);
        g.drawString(text, x, y);
    }
}
