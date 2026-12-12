import dev.spectralgi.NativeBridge;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * A captured scene (.sgscene) in the REAL-TIME renderer with DLSS Ray Reconstruction, headless: a still camera, the DLSS
 * output read back every frame after a settle period; per region of a 4x4 grid the mean |difference| of consecutive frames
 * (8-bit green, the image before vanilla's composite) - temporal instability of the reconstruction alone.
 * java --enable-native-access=ALL-UNNAMED -cp <jar> [-Dmode=3] [-Dflags=137] [-Dbounces=12]
 *   [-Dframes=160] [-Dmeasure=40] [-Dpng=last.png] [-Dradius=256] [-DmaxMad=...] RtDlss.java <scene.sgscene>
 */
public final class RtDlss {
    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int mode = Integer.getInteger("mode", 3), flags = Integer.getInteger("flags", 1 | 8 | 128), bounces = Integer.getInteger("bounces", 12);
        int frames = Integer.getInteger("frames", 160), measure = Integer.getInteger("measure", 40);
        if (measure < 1 || frames <= measure) throw new IllegalArgumentException("Need frames > measure > 0");
        Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object s = load.invoke(null, Path.of(a[0]));
        float[] camera = ((float[]) sc.getField("camera").get(s)).clone();
        final int OW = 2560, OH = 1600;
        camera[13] = (float) OW / OH;
        // Older captures can contain more sections than their original five-chunk coverage fade.
        if (System.getProperty("radius") != null) camera[23] = Float.parseFloat(System.getProperty("radius"));
        if (System.getProperty("sun") != null) { String[] s3 = System.getProperty("sun").split(","); float x = Float.parseFloat(s3[0]), y = Float.parseFloat(s3[1]), z = Float.parseFloat(s3[2]), l = (float) Math.sqrt(x * x + y * y + z * z); camera[14] = x / l; camera[15] = y / l; camera[16] = z / l; }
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
            int[] size = NativeBridge.dlss(OW, OH, mode);
            if (size == null) throw new IllegalStateException(NativeBridge.dlssStatus());
            ByteBuffer prev = ByteBuffer.allocateDirect(OW * OH * 4).order(ByteOrder.nativeOrder()), cur = ByteBuffer.allocateDirect(OW * OH * 4).order(ByteOrder.nativeOrder());
            double[][] sum = new double[4][4]; int n = 0;
            final float step = Float.parseFloat(System.getProperty("timestep", "0"));   // seconds per frame (the game: time runs)
            for (int f = 0; f < frames; ++f) {
                camera[18] += step;
                NativeBridge.render(0, size[0], size[1], camera, flags, bounces, 0);
                if (f >= frames - measure - 1) {
                    if (!NativeBridge.dlssActive()) throw new IllegalStateException(NativeBridge.dlssStatus());
                    NativeBridge.readback(cur);
                    String burst = System.getProperty("burst");   // directory: burst-NNN.png like the game's qaBurst (FrameJitter)
                    if (burst != null && f > frames - measure - 1) {
                        java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(OW, OH, java.awt.image.BufferedImage.TYPE_INT_RGB);
                        boolean sky = Boolean.getBoolean("sky");
                        for (int y = 0; y < OH; ++y) for (int x = 0; x < OW; ++x) {
                            int k = 4 * (y * OW + x);
                            // RGB already contains coverage and bloom; match the premultiplied game composite.
                            int bg = sky ? 255 - (cur.get(k + 3) & 255) : 0;
                            int r = Math.min(255, (cur.get(k) & 255) + 170 * bg / 255);
                            int g = Math.min(255, (cur.get(k + 1) & 255) + 200 * bg / 255);
                            int b = Math.min(255, (cur.get(k + 2) & 255) + bg);
                            im.setRGB(x, OH - 1 - y, (r << 16) | (g << 8) | b);
                        }
                        new java.io.File(burst).mkdirs();
                        javax.imageio.ImageIO.write(im, "png", new java.io.File(burst, String.format("burst-%03d.png", f - (frames - measure))));
                    }
                    if (f > frames - measure - 1) {
                        for (int ry = 0; ry < 4; ++ry) for (int rx = 0; rx < 4; ++rx) {
                            long d = 0; int c = 0;
                            for (int y = ry * OH / 4; y < (ry + 1) * OH / 4; y += 2) for (int x = rx * OW / 4; x < (rx + 1) * OW / 4; x += 2) {
                                int k = 4 * (y * OW + x); d += Math.abs((cur.get(k + 1) & 255) - (prev.get(k + 1) & 255)); ++c;
                            }
                            sum[ry][rx] += d / (double) c;
                        }
                        ++n;
                    }
                    ByteBuffer t = prev; prev = cur; cur = t;
                }
            }
            double all = 0;
            StringBuilder sb = new StringBuilder();
            for (int ry = 0; ry < 4; ++ry) { sb.append("   "); for (int rx = 0; rx < 4; ++rx) { double v = sum[ry][rx] / n; all += v / 16; sb.append(String.format("%6.2f", v)); } sb.append('\n'); }
            System.out.printf("mode %d flags %d: mean |frame difference| %.3f (render %dx%d); per region (rows as read back):%n%s", mode, flags, all, size[0], size[1], sb);
            float exposure = NativeBridge.exposure();
            if (!(exposure > 0 && Float.isFinite(exposure))) throw new AssertionError("Invalid exposure: " + exposure);
            System.out.printf("exposure %.5f%n", exposure);
            double limit = Double.parseDouble(System.getProperty("maxMad", "Infinity"));
            if (!(all <= limit)) throw new AssertionError("Stationary frame difference " + all + " exceeds " + limit);
            String png = System.getProperty("png");
            if (png != null) {
                java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(OW, OH, java.awt.image.BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < OH; ++y) for (int x = 0; x < OW; ++x) { int k = 4 * (y * OW + x); im.setRGB(x, OH - 1 - y, ((prev.get(k) & 255) << 16) | ((prev.get(k + 1) & 255) << 8) | (prev.get(k + 2) & 255)); }
                javax.imageio.ImageIO.write(im, "png", new java.io.File(png));
            }
        } finally { NativeBridge.close(); }
    }
}
