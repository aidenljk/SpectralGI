import java.awt.*; import java.awt.image.BufferedImage; import javax.imageio.ImageIO; import java.io.File;
public class Sheet { public static void main(String[] a) throws Exception {
 int cols = 2, tw = 960, th = 540, gap = 12, n = a.length - 1, rows = (n + cols - 1) / cols;
 BufferedImage out = new BufferedImage(cols * tw + (cols + 1) * gap, rows * th + (rows + 1) * gap, BufferedImage.TYPE_INT_RGB);
 Graphics2D g = out.createGraphics(); g.setColor(new Color(18, 18, 18)); g.fillRect(0, 0, out.getWidth(), out.getHeight());
 g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
 for (int i = 0; i < n; ++i) { BufferedImage im = ImageIO.read(new File(a[i + 1])); int r = i / cols, c = i % cols;
  int x = gap + c * (tw + gap), y = gap + r * (th + gap); if (n % cols == 1 && i == n - 1) x = (out.getWidth() - tw) / 2; g.drawImage(im, x, y, tw, th, null); }
 g.dispose(); ImageIO.write(out, "png", new File(a[0])); } }