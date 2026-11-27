import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import javax.imageio.ImageIO;

/**
 * Raw beauty.exr (ExrWriter layout) -> PNG with the real-time display curve, optionally cropped and enlarged:
 * java ExrView.java <w> <h> <in.exr> <out.png> <exposure> [x0 y0 cw ch zoom]
 */
public final class ExrView {
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        float exposure = Float.parseFloat(a[4]);
        int x0 = a.length > 5 ? Integer.parseInt(a[5]) : 0, y0 = a.length > 6 ? Integer.parseInt(a[6]) : 0;
        int cw = a.length > 7 ? Integer.parseInt(a[7]) : w, ch = a.length > 8 ? Integer.parseInt(a[8]) : h, zoom = a.length > 9 ? Integer.parseInt(a[9]) : 1;
        byte[] all = Files.readAllBytes(Path.of(a[2]));
        long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        BufferedImage img = new BufferedImage(cw * zoom, ch * zoom, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < ch; ++y) {
            int base = (int)(first + (y0 + y) * rowBytes + 8);
            for (int x = 0; x < cw; ++x) {
                int px = x0 + x;
                float[] c = {b.getFloat(base + 4 * (2 * w + px)), b.getFloat(base + 4 * (w + px)), b.getFloat(base + 4 * px)};
                int p = 0;
                for (int k = 0; k < 3; ++k) {
                    float v = Math.max(0, c[k]) * exposure;
                    float film = Math.min(1, Math.max(0, (v * (2.51f * v + .03f)) / (v * (2.43f * v + .59f) + .14f)));
                    float g = film <= .0031308f ? 12.92f * film : (float)(1.055 * Math.pow(film, 1 / 2.4) - .055);
                    p = p << 8 | Math.round(Math.min(1, Math.max(0, g)) * 255);
                }
                for (int dy = 0; dy < zoom; ++dy) for (int dx = 0; dx < zoom; ++dx) img.setRGB(x * zoom + dx, y * zoom + dy, p);
            }
        }
        ImageIO.write(img, "png", new File(a[3]));
    }
}
