import dev.spectralgi.NativeBridge;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Real-time GPU time of a captured scene (.sgscene), headless, DLSS at 2560x1600 (or -Dmode=-1: OptiX denoiser at
 * 853x533): median / p90 of the renderer's own per-frame GPU time after a warm-up. Works with older jars (same API).
 * java --enable-native-access=ALL-UNNAMED -cp <jar> [-Dframes=480] [-Dweather=true] RtTime.java <scene>
 * -Dweather=true also advances the integrated wind travel, instead of timing a cached sky.
 * -Ddrift=4 moves the camera on the X axis at four blocks per second. -Dlook=true enables bloom and night.
 * -Dgeometry=0,1,2 overrides the recorded near-field mesh level on a wave-enabled capture.
 * -Dwall=true reports first render, slowest subsequent call and its frame, last call and render total in ms.
 * -Dprepare=true exercises live compilation polls before the render timer. -Dpack=path.sgi overlays a pack.
 * -DpreloadTransmission=true also waits for the optional scalar walk on supporting builds.
 * It implies -Dprepare=true. Use it for repeatable timing across cold and warm runs.
 * Set SPECTRALGI_PROFILE=1 to print per-stage costs (synchronises the render stream).
 */
public final class RtTime {
    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int mode = Integer.getInteger("mode", 3), flags = Integer.getInteger("flags", 137), bounces = Integer.getInteger("bounces", 12);
        int frames = Integer.getInteger("frames", 300);
        Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object s = load.invoke(null, Path.of(a[0]));
        float[] camera = ((float[]) sc.getField("camera").get(s)).clone();
        final int OW = Integer.getInteger("width", 2560), OH = Integer.getInteger("height", 1600);
        if (OW < 1 || OH < 1 || (long)OW * OH > Integer.MAX_VALUE / 4) throw new IllegalArgumentException("Image size");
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
        if (System.getProperty("pack") != null) {
            Class<?> program = Class.forName("dev.spectralgi.api.GraphicsProgram");
            Object original = program.getMethod("embedded", float[].class).invoke(null, camera);
            Object extra = program.getMethod("compile", String.class).invoke(null,
                    java.nio.file.Files.readString(Path.of(System.getProperty("pack"))));
            Object active = program.getMethod("overlay", program).invoke(original, extra);
            camera = (float[]) program.getMethod("apply", float[].class).invoke(active, camera);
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
            int w = 853, h = 533;
            if (mode >= 0) {
                int[] size = NativeBridge.dlss(OW, OH, mode);
                if (size == null) throw new IllegalStateException(NativeBridge.dlssStatus());
                w = size[0]; h = size[1];
            }
            if (frames < 3) throw new IllegalArgumentException("At least three frames");
            boolean weather = Boolean.getBoolean("weather");
            if (weather && (camera.length < 128 || ((int)camera[32] & 3) == 0))
                throw new IllegalArgumentException("Weather benchmark needs an extended sky capture");
            if (Boolean.getBoolean("look")) NativeBridge.look(.35f, .7f);
            float drift = Float.parseFloat(System.getProperty("drift", "0"));
            int grid = Integer.getInteger("grid", 0);
            boolean preload = Boolean.getBoolean("preloadTransmission");
            if (preload || Boolean.getBoolean("prepare")) {
                Class<?> program = Class.forName("dev.spectralgi.api.GraphicsProgram");
                Object active = program.getMethod("embedded", float[].class).invoke(null, camera);
                Method poll = preload
                        ? NativeBridge.class.getMethod("prepareLive", int.class, program, boolean.class)
                        : NativeBridge.class.getMethod("prepareLive", int.class, program);
                Object[] prepare = preload ? new Object[]{flags, active, true} : new Object[]{flags, active};
                long start = System.nanoTime(), worst = 0;
                int polls = 0;
                for (;;) {
                    long before = System.nanoTime();
                    boolean ready = (boolean) poll.invoke(null, prepare);
                    long now = System.nanoTime();
                    ++polls;
                    worst = Math.max(worst, now - before);
                    if (ready) {
                        System.out.printf("prepare calls %d elapsed %.3f ms max %.3f ms preload %b%n",
                                polls, (now - start) * 1e-6, worst * 1e-6, preload);
                        break;
                    }
                    if (now - start > 240_000_000_000L) throw new AssertionError("Live compile timeout");
                    Thread.sleep(8);
                }
            }
            double[] ms = new double[frames];
            double[] wall = Boolean.getBoolean("wall") ? new double[frames] : null;
            float start = camera[0], travel = weather ? camera[48] : 0;
            for (int f = 0; f < frames; ++f) {
                float elapsed = (f + 1) / 60f;
                camera[18] += 1f / 60;
                camera[0] = start + elapsed * drift;
                if (weather && camera[49] > 0) camera[48] = travel + camera[37] * elapsed;
                long before = wall == null ? 0 : System.nanoTime();
                ms[f] = renderAt != null ? (double)renderAt.invoke(null, 0, w, h, camera, flags, bounces, grid, medium)
                        : NativeBridge.render(0, w, h, camera, flags, bounces, grid);
                if (wall != null) wall[f] = (System.nanoTime() - before) * 1e-6;
            }
            if (wall != null) {
                int peak = 1;
                for (int i = 2; i < frames; ++i) if (wall[i] > wall[peak]) peak = i;
                System.out.printf("wall ms first %.3f subsequent max %.3f at frame %d last %.3f total %.3f%n",
                        wall[0], wall[peak], peak, wall[frames - 1], Arrays.stream(wall).sum());
            }
            if (mode >= 0 && (flags & 8) != 0 && (flags & 32) == 0 && !NativeBridge.dlssActive())
                throw new IllegalStateException(NativeBridge.dlssStatus());
            double[] tail = Arrays.copyOfRange(ms, frames / 3, frames);
            for (double value : tail) if (!(value > 0 && Double.isFinite(value)))
                throw new IllegalStateException("Invalid GPU timer " + value);
            Arrays.sort(tail);
            System.out.printf("flags %d bounces %d %dx%d: GPU ms median %.3f p90 %.3f p99 %.3f mean %.3f%n",
                    flags, bounces, w, h, tail[tail.length / 2], tail[tail.length * 9 / 10],
                    tail[tail.length * 99 / 100], Arrays.stream(tail).average().orElseThrow());
        } finally { NativeBridge.close(); }
    }
}
