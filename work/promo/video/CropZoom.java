import java.awt.image.BufferedImage; import javax.imageio.ImageIO; import java.io.File;
public class CropZoom { public static void main(String[] a) throws Exception { BufferedImage in = ImageIO.read(new File(a[0]));
 int x = Integer.parseInt(a[2]), y = Integer.parseInt(a[3]), w = Integer.parseInt(a[4]), h = Integer.parseInt(a[5]), z = Integer.parseInt(a[6]);
 BufferedImage o = new BufferedImage(w * z, h * z, BufferedImage.TYPE_INT_RGB);
 for (int j = 0; j < h * z; ++j) for (int i = 0; i < w * z; ++i) o.setRGB(i, j, in.getRGB(x + i / z, y + j / z));
 ImageIO.write(o, "png", new File(a[1])); } }