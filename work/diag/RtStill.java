import dev.spectralgi.NativeBridge;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * A captured scene (.sgscene) in the REAL-TIME renderer, headless, without DLSS: N frames at W x H (default the reference
 * accumulation, flags 1|32: converged, unbiased), the displayed (tone-mapped) image written as PNG. Also prints the mean
 * sRGB of an optional region (-Droi=x0,y0,x1,y1 in pixels).
 * java --enable-native-access=ALL-UNNAMED -cp <jar> RtStill.java <scene> <out.png> ['-Dw=1280'] ['-Dh=800'] ['-Dflags=33']
 *   ['-Dbounces=12'] ['-Dframes=400'] ['-Dpitch=deg'] (overrides the camera pitch: looks down)
 */
public final class RtStill {
    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int W = Integer.getInteger("w", 1280), H = Integer.getInteger("h", 800);
        int flags = Integer.getInteger("flags", 1 | 32), bounces = Integer.getInteger("bounces", 12), frames = Integer.getInteger("frames", 400);
        Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object s = load.invoke(null, Path.of(a[0]));
        float[] camera = ((float[]) sc.getField("camera").get(s)).clone();
        camera[13] = (float) W / H;
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.origin(sc.getField("originX").getDouble(s), sc.getField("originZ").getDouble(s));
            int aw = sc.getField("atlasW").getInt(s), ah = sc.getField("atlasH").getInt(s);
            NativeBridge.atlas(aw, ah, (ByteBuffer) sc.getField("atlas").get(s));
            int rows = sc.getField("atlasUvRows").getInt(s);
            if (rows > 0) NativeBridge.atlasRows(rows);
            ByteBuffer spec = (ByteBuffer) sc.getField("spec").get(s), normal = (ByteBuffer) sc.getField("normal").get(s);
            if (spec != null && normal != null && sc.getField("pbrW").getInt(s) == aw) NativeBridge.pbrAtlas(aw, ah, spec, normal);
            for (Object sec : (List<?>) sc.getField("sections").get(s)) {
                Class<?> rc = sec.getClass();
                int x = (int) rc.getMethod("x").invoke(sec), y = (int) rc.getMethod("y").invoke(sec), z = (int) rc.getMethod("z").invoke(sec);
                int count = (int) rc.getMethod("count").invoke(sec);
                ByteBuffer q = (ByteBuffer) rc.getMethod("quads").invoke(sec);
                if (count > 0) NativeBridge.section(x, y, z, q.duplicate().order(ByteOrder.nativeOrder()), count);
            }
            ByteBuffer out = ByteBuffer.allocateDirect(W * H * 8).order(ByteOrder.nativeOrder());
            for (int f = 0; f < frames; ++f) NativeBridge.render(0, W, H, camera, flags, bounces, 0);
            NativeBridge.readback(out);
            java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(W, H, java.awt.image.BufferedImage.TYPE_INT_RGB);
            double[] roi = {0, 0, 0}; int n = 0;
            int[] r = System.getProperty("roi") == null ? null : java.util.Arrays.stream(System.getProperty("roi").split(",")).mapToInt(Integer::parseInt).toArray();
            for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
                int k = 4 * (y * W + x), cr = out.get(k) & 255, cg = out.get(k + 1) & 255, cb = out.get(k + 2) & 255;
                int iy = H - 1 - y;
                im.setRGB(x, iy, (cr << 16) | (cg << 8) | cb);
                if (r != null && x >= r[0] && x < r[2] && iy >= r[1] && iy < r[3]) { roi[0] += cr; roi[1] += cg; roi[2] += cb; ++n; }
            }
            javax.imageio.ImageIO.write(im, "png", new java.io.File(a[1]));
            if (n > 0) System.out.printf("roi mean sRGB %.1f %.1f %.1f (%d px)%n", roi[0] / n, roi[1] / n, roi[2] / n, n);
        } finally { NativeBridge.close(); }
    }
}
