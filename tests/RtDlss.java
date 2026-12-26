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
 * -Dmode=-1 uses the native-resolution non-DLSS path. With -DendAtCapture=true and -Dtimestep=...,
 * animate the preceding frames and finish at the frozen timestamp, for an aligned still / motion pair.
 * -Dyaw=8 turns through 8 degrees in the final measure frames and returns to the captured pose.
 * The aligned metric includes interpolation blur and genuine scene changes when time advances.
 * java --enable-native-access=ALL-UNNAMED -cp <jar> [-Dmode=3] [-Dflags=137] [-Dbounces=12]
 *   [-Dframes=160] [-Dmeasure=40] [-Dpng=last.png] [-Dradius=256] [-DmaxMad=...] RtDlss.java <scene.sgscene>
 */
public final class RtDlss {
    // Rotate each axis from the captured pose, avoiding incremental drift.
    // The final frame always has the exact original pose for still-vs-turn checks.
    static void yaw(float[] camera, float[] base, double degrees) {
        double a = Math.toRadians(degrees), cos = Math.cos(a), sin = Math.sin(a);
        for (int i = 3; i <= 9; i += 3) {
            camera[i] = (float)(cos * base[i] + sin * base[i+2]);
            camera[i+2] = (float)(cos * base[i+2] - sin * base[i]);
        }
    }

    /** Pure rotation has depth-independent flow. Align the previous output
     * before measuring changes. Discard newly uncovered frame borders. */
    static final class Motion {
        double abs, squared, worst;
        long count;
        private static double dot(float[] a, int i, float[] b, int j) {
            return a[i]*(double)b[j] + a[i+1]*(double)b[j+1] + a[i+2]*(double)b[j+2];
        }
        private static double green(ByteBuffer b, int pixel, double t) {
            double a = b.get(4*pixel+1) & 255;
            return a + ((b.get(4*pixel+5) & 255) - a) * t;
        }
        void measure(ByteBuffer cur, ByteBuffer prev, int w, int h, float[] c, float[] p) {
            double[] m = new double[9];
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++)
                m[3*i+j] = dot(p, 3+3*i, c, 3+3*j);
            double dx = c[12] * c[13], dy = c[12], change = 0;
            int n = 0;
            for (int y = 0; y < h; y += 2) {
                double v = ((2.*y+1)/h-1)*dy;
                for (int x = 0; x < w; x += 2) {
                    double u = ((2.*x+1)/w-1)*dx;
                    double z = m[0] + m[1]*u + m[2]*v;
                    if (z < 1.e-5) continue;
                    double px = .5*(w-1 + w*(m[3]+m[4]*u+m[5]*v)/(z*dx));
                    double py = .5*(h-1 + h*(m[6]+m[7]*u+m[8]*v)/(z*dy));
                    if (!(px >= 0 && px < w-1 && py >= 0 && py < h-1)) continue;
                    int i = (int)px + w * (int)py;
                    double a = green(prev, i, px-(int)px), b = green(prev, i+w, px-(int)px);
                    double d = (cur.get(4*(x+w*y)+1) & 255) - (a + (b-a)*(py-(int)py));
                    change += Math.abs(d);
                    squared += d*d;
                    n++;
                }
            }
            if (n == 0) throw new IllegalArgumentException("Turn has no overlapping pixels");
            abs += change;
            count += n;
            worst = Math.max(worst, change/n);
        }
        void report(double degrees) {
            System.out.printf("turn %.3f deg: aligned green MAD %.4f, rms %.4f, worst frame %.4f, %d samples%n",
                    degrees, abs/count, Math.sqrt(squared/count), worst, count);
            if (!(abs/count <= Double.parseDouble(System.getProperty("maxAlignedMad", "Infinity"))))
                throw new AssertionError("Motion-compensated green difference exceeded limit");
        }
    }

    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int mode = Integer.getInteger("mode", 3), flags = Integer.getInteger("flags", 1 | 8 | 128), bounces = Integer.getInteger("bounces", 12);
        int frames = Integer.getInteger("frames", 160), measure = Integer.getInteger("measure", 40);
        if (measure < 1 || frames <= measure) throw new IllegalArgumentException("Need frames > measure > 0");
        Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object s = load.invoke(null, Path.of(a[0]));
        float[] camera = ((float[]) sc.getField("camera").get(s)).clone();
        final int OW = Integer.getInteger("width", 2560), OH = Integer.getInteger("height", 1600);
        if (OW < 4 || OH < 4 || (long)OW * OH > Integer.MAX_VALUE / 4) throw new IllegalArgumentException("Image size");
        camera[13] = (float) OW / OH;
        // A headless replay has no world from which to query the eye's tint.
        // Keep these standalone drivers runnable against jars before renderAt.
        Method renderAt = null;
        int medium = 0;
        try {
            medium = sc.getField("cameraMedium").getInt(s);
            if (medium != 0) renderAt = NativeBridge.class.getMethod("renderAt", int.class, int.class,
                    int.class, float[].class, int.class, int.class, int.class, int.class);
        } catch (NoSuchMethodException | NoSuchFieldException legacy) { /* flag-only camera */ }
        if (System.getProperty("manual") != null) {
            camera[27] = Float.parseFloat(System.getProperty("manual"));
            if (!(camera[27] > 0 && Float.isFinite(camera[27])))
                throw new IllegalArgumentException("Expected a finite positive manual exposure");
        }
        int display = Integer.getInteger("perceptualDisplay", -1);
        if (display != -1) {
            if (display < 0 || display > 1) throw new IllegalArgumentException("Use -DperceptualDisplay=0 or 1");
            if (camera.length < 128) camera = java.util.Arrays.copyOf(camera, 128);
            camera[32] = ((int)camera[32] & ~262144) | (display << 18);
        }
        int natural = Integer.getInteger("naturalWater", -1);
        if (natural != -1) {
            if (natural < 0 || natural > 1) throw new IllegalArgumentException("Use -DnaturalWater=0 or 1");
            if (camera.length < 128) camera = java.util.Arrays.copyOf(camera, 128);
            camera[32] = ((int)camera[32] & ~131072) | (natural << 17);
        }
        // Keep single-file launch against old jars. Ask the selected
        // jar to validate its own weather layout and preserve the pack.
        String foam = System.getProperty("whitecaps"), powder = System.getProperty("snowCoating");
        if (foam != null || powder != null) {
            var type = Class.forName("dev.spectralgi.api.Environment");
            Object env = type.getMethod("from",float[].class).invoke(null,(Object)camera);
            if (foam != null) {
                float strength = Float.parseFloat(foam);
                if (camera.length < 160 || camera[128] != -73912 || !(strength >= 0 && strength <= 3))
                    throw new IllegalArgumentException("Use -Dwhitecaps=0..3 with a whitecap capture");
                type.getMethod("whitecaps",float.class).invoke(env,strength);
            }
            if (powder != null) {
                var snow = Class.forName("dev.spectralgi.api.SnowCoating");
                Object coating = snow.getMethod("parse",String.class).invoke(null,powder);
                type.getMethod("snowCoating",snow).invoke(env,coating);
            }
            camera = (float[])type.getMethod("snapshot").invoke(env);
        }
        int geometry = Integer.getInteger("geometry", -1);
        if (geometry != -1) {
            if (geometry < 0 || geometry > 2 || camera.length < 128 || ((int)camera[32] & 4) == 0)
                throw new IllegalArgumentException("Mesh benchmark needs wind waves and a geometry level from 0 to 2");
            camera[32] = ((int)camera[32] & ~192) | (geometry == 0 ? 0 : geometry == 1 ? 64 : 192);
        }
        int spectrum = Integer.getInteger("waveSpectrum", -1);
        if (spectrum != -1) {
            if (spectrum < 0 || spectrum > 1 || camera.length < 128 || ((int)camera[32] & 4) == 0)
                throw new IllegalArgumentException("Use -DwaveSpectrum=0 or 1 with a wind-wave capture");
            camera[32] = ((int)camera[32] & ~16384) | (spectrum << 14);
        }
        // Older captures can contain more sections than their original five-chunk coverage fade.
        if (System.getProperty("radius") != null) camera[23] = Float.parseFloat(System.getProperty("radius"));
        if (System.getProperty("sun") != null) { String[] s3 = System.getProperty("sun").split(","); float x = Float.parseFloat(s3[0]), y = Float.parseFloat(s3[1]), z = Float.parseFloat(s3[2]), l = (float) Math.sqrt(x * x + y * y + z * z); camera[14] = x / l; camera[15] = y / l; camera[16] = z / l; }
        int diffuse = Integer.getInteger("roughDiffuse", -1);
        if (diffuse != -1) {
            if (diffuse < 0 || diffuse > 1) throw new IllegalArgumentException("Use -DroughDiffuse=0 or 1");
            if (camera.length < 128) camera = java.util.Arrays.copyOf(camera, 128);
            camera[32] = ((int)camera[32] & ~65536) | (diffuse << 16);
        }
        // Use the stable camera flags so the same driver also compiles against older jars.
        int falls = Integer.getInteger("falls", -1);
        if (falls != -1) {
            if (falls < 0 || falls > 3 || camera.length < 128 || ((int)camera[32] & 4) == 0)
                throw new IllegalArgumentException("Use -Dfalls=0 (off), 1 (sheet), 2 (+spray), 3 (+mist) with wind waves");
            camera[32] = ((int)camera[32] & ~1792) | (256 * ((1 << falls) - 1));
        }
        NativeBridge.load();
        try {
            try {
                sc.getMethod("uploadRealtime").invoke(s);
            } catch (NoSuchMethodException legacy) {
                // Retain the pre-SDK path for comparisons with older jars.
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
            }
            if (Boolean.getBoolean("look")) NativeBridge.look(.35f, .7f);
            float fog = Float.parseFloat(System.getProperty("fog", "0"));
            if (fog > 0) NativeBridge.terrainFog(.75f * fog, fog, false, .66f, .79f, .88f, 1, .16f);
            int grid = Integer.getInteger("grid", 0);
            int[] size = mode == -1 ? new int[]{OW, OH} : NativeBridge.dlss(OW, OH, mode);
            if (size == null) throw new IllegalStateException(NativeBridge.dlssStatus());
            ByteBuffer prev = ByteBuffer.allocateDirect(OW * OH * 4).order(ByteOrder.nativeOrder()), cur = ByteBuffer.allocateDirect(OW * OH * 4).order(ByteOrder.nativeOrder());
            double[][] sum = new double[4][4], color = new double[4][4];
            int n = 0;
            final float step = Float.parseFloat(System.getProperty("timestep", "0"));   // seconds per frame (the game: time runs)
            boolean align = Boolean.getBoolean("endAtCapture");
            final double turn = Double.parseDouble(System.getProperty("yaw", "0"));
            if (!Double.isFinite(turn)) throw new IllegalArgumentException("Nonfinite yaw");
            final Motion motion = new Motion();
            final float[] base = camera.clone(), last = camera.clone();
            float end = camera[18], travel = camera.length >= 128 ? camera[48] : 0;
            for (int f = 0; f < frames; ++f) {
                if (turn != 0) yaw(camera, base, Math.max(-1., (f+1.-frames)/measure) * turn);
                float offset = (f + 1 - frames) * step;
                camera[18] = align ? end + offset : camera[18] + step;
                if (camera.length >= 128 && camera[49] > 0)
                    camera[48] = align ? travel + offset * camera[37] : camera[48] + step * camera[37];
                if (renderAt != null) renderAt.invoke(null, 0, size[0], size[1], camera, flags, bounces, grid, medium);
                else NativeBridge.render(0, size[0], size[1], camera, flags, bounces, grid);
                if (f >= frames - measure - 1) {
                    if (mode >= 0 && !NativeBridge.dlssActive()) throw new IllegalStateException(NativeBridge.dlssStatus());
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
                        if (turn != 0) motion.measure(cur, prev, OW, OH, camera, last);
                        for (int ry = 0; ry < 4; ++ry) for (int rx = 0; rx < 4; ++rx) {
                            long d = 0, chroma = 0; int c = 0;
                            for (int y = ry * OH / 4; y < (ry + 1) * OH / 4; y += 2) for (int x = rx * OW / 4; x < (rx + 1) * OW / 4; x += 2) {
                                int k = 4 * (y * OW + x);
                                int dr = (cur.get(k) & 255) - (prev.get(k) & 255);
                                int dg = (cur.get(k + 1) & 255) - (prev.get(k + 1) & 255);
                                int db = (cur.get(k + 2) & 255) - (prev.get(k + 2) & 255);
                                d += Math.abs(dg);
                                chroma += Math.abs(dr - dg) + Math.abs(db - dg);
                                ++c;
                            }
                            sum[ry][rx] += d / (double) c;
                            color[ry][rx] += chroma / (2.0 * c);
                        }
                        ++n;
                    }
                    if (turn != 0) System.arraycopy(camera, 0, last, 0, 14);
                    ByteBuffer t = prev; prev = cur; cur = t;
                }
            }
            double all = 0;
            StringBuilder sb = new StringBuilder();
            for (int ry = 0; ry < 4; ++ry) { sb.append("   "); for (int rx = 0; rx < 4; ++rx) { double v = sum[ry][rx] / n; all += v / 16; sb.append(String.format("%6.2f", v)); } sb.append('\n'); }
            System.out.printf("mode %d flags %d: mean |frame difference| %.3f (render %dx%d); per region (rows as read back):%n%s", mode, flags, all, size[0], size[1], sb);
            double chroma = 0, worst = 0;
            for (double[] row : color) for (double change : row) {
                chroma += change / (16 * n);
                worst = Math.max(worst, change / n);
            }
            System.out.printf("chroma frame MAD %.4f max tile %.4f%n", chroma, worst);
            if (turn != 0) motion.report(turn);
            float exposure = NativeBridge.exposure();
            if (!(exposure > 0 && Float.isFinite(exposure))) throw new AssertionError("Invalid exposure: " + exposure);
            System.out.printf("exposure %.5f%n", exposure);
            double limit = Double.parseDouble(System.getProperty("maxMad", "Infinity"));
            if (!(all <= limit)) throw new AssertionError("Frame difference " + all + " exceeds " + limit);
            String png = System.getProperty("png");
            if (png != null) {
                java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(OW, OH, java.awt.image.BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < OH; ++y) for (int x = 0; x < OW; ++x) { int k = 4 * (y * OW + x); im.setRGB(x, OH - 1 - y, ((prev.get(k) & 255) << 16) | ((prev.get(k + 1) & 255) << 8) | (prev.get(k + 2) & 255)); }
                javax.imageio.ImageIO.write(im, "png", new java.io.File(png));
            }
        } finally { NativeBridge.close(); }
    }
}
