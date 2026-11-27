import java.awt.image.BufferedImage; import javax.imageio.ImageIO; import java.io.File;
public class Crop { public static void main(String[] a) throws Exception { BufferedImage in = ImageIO.read(new File(a[0]));
 int x = Integer.parseInt(a[2]), y = Integer.parseInt(a[3]), w = Integer.parseInt(a[4]), h = Integer.parseInt(a[5]);
 ImageIO.write(in.getSubimage(x, y, w, h), "png", new File(a[1])); } }