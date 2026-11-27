import java.nio.file.*;

/** Raw beauty.exr values at given pixels (ExrOutliers' coordinates). java ExrPixel.java <w> <h> <x,y;x,y...> <a.exr> ... */
public final class ExrPixel {
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        String[] pts = a[2].split(";");
        for (int k = 3; k < a.length; ++k) {
            double[][] c = ExrOutliers.rgb(Path.of(a[k]), w, h);
            StringBuilder b = new StringBuilder(String.format("%-48s", a[k]));
            for (String p : pts) {
                int x = Integer.parseInt(p.split(",")[0]), y = Integer.parseInt(p.split(",")[1]);
                double sum = 0; int n = 0;                       // the pixel and its 3x3 neighbourhood mean
                for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx) {
                    int xx = Math.min(w - 1, Math.max(0, x + dx)), yy = Math.min(h - 1, Math.max(0, y + dy));
                    sum += ExrOutliers.lum(c[(h - 1 - yy) * w + xx]); ++n;
                }
                b.append(String.format("  (%d,%d) %.3g [3x3 %.3g]", x, y, ExrOutliers.lum(c[(h - 1 - y) * w + x]), sum / n));
            }
            System.out.println(b);
        }
    }
}
