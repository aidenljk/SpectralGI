import java.lang.reflect.*;
import java.nio.*;
import java.nio.file.*;
import java.util.Properties;

/**
 * Adaptive warm start across frames: renders `frames` frames of a snapshot (the camera turning 0.3 degrees per frame)
 * for `ms` each, cold (every frame from scratch) and warm (NativeBridge.offlineWarmAdaptive), and prints per frame
 * the image iterations and the error estimates (RenderQueue.metrics).
 * java -cp <jar>;. WarmTest.java <job file> <game dir> <w> <h> <frames> <ms>
 */
public final class WarmTest {
    static Object call(Class<?> c, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = c.getDeclaredMethod(name, types); m.setAccessible(true); return m.invoke(null, args);
    }
    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(Path.of(a[0]))) { p.load(in); }
        Path scene = Path.of(a[1]).resolve(p.getProperty("scene").replace("\\\\", "\\"));
        int w = Integer.parseInt(a[2]), h = Integer.parseInt(a[3]), frames = Integer.parseInt(a[4]), ms = Integer.parseInt(a[5]);
        Class<?> nb = Class.forName("dev.spectralgi.NativeBridge"), ss = Class.forName("dev.spectralgi.SceneSnapshot");
        Class<?> os = Class.forName("dev.spectralgi.OfflineSettings"), rq = Class.forName("dev.spectralgi.RenderQueue");
        nb.getMethod("load").invoke(null);
        Object snap = call(ss, "load", new Class<?>[]{Path.class}, scene);
        Method upload = ss.getDeclaredMethod("upload"); upload.setAccessible(true); upload.invoke(snap);
        Field camF = ss.getDeclaredField("camera"); camF.setAccessible(true); float[] cam0 = (float[])camF.get(snap);
        Field medF = ss.getDeclaredField("cameraMedium"); medF.setAccessible(true); int medium = (int)medF.get(snap);
        Object settings = call(os, "load", new Class<?>[]{Properties.class}, p);
        Method toNative = os.getDeclaredMethod("toNative", int.class); toNative.setAccessible(true);
        float[] s = (float[])toNative.invoke(settings, medium);
        Method begin = nb.getMethod("offlineBegin", int.class, int.class, float[].class, float[].class, float[].class, boolean.class);
        Method render = nb.getMethod("offlineRender", int.class, int.class, int.class, int.class, int.class);
        Method read = nb.getMethod("offlineRead", ByteBuffer.class, ByteBuffer.class, ByteBuffer.class, ByteBuffer.class, ByteBuffer.class);
        Method warmM = nb.getMethod("offlineWarmAdaptive", int.class), passes = nb.getMethod("offlinePasses"), summary = nb.getMethod("offlineAdaptive");
        Method metrics = rq.getDeclaredMethod("metrics", FloatBuffer.class, FloatBuffer.class, int.class); metrics.setAccessible(true);
        for (boolean warm : new boolean[]{false, true}) {
            float[] prev = null;
            for (int f = 0; f < frames; ++f) {
                float[] cam = cam0.clone();
                double ang = Math.toRadians(.3 * f), c = Math.cos(ang), sn = Math.sin(ang);
                for (int v : new int[]{3, 6, 9}) {           // rotate forward / right / up about the world y axis
                    float x = cam[v], z = cam[v + 2];
                    cam[v] = (float)(c * x - sn * z); cam[v + 2] = (float)(sn * x + c * z);
                }
                cam[13] = (float)w / h;
                warmM.invoke(null, !warm || f == 0 ? 0 : f == 2 ? 2 : 1);
                begin.invoke(null, w, h, s, cam, prev, true);
                long t0 = System.nanoTime();
                while ((System.nanoTime() - t0) / 1e6 < ms) render.invoke(null, 1, 0, 0, w, h);
                ByteBuffer sum = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder()), sq = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder());
                read.invoke(null, sum, sq, null, null, null);
                Object m = metrics.invoke(null, sum.asFloatBuffer(), sq.asFloatBuffer(), w * h);
                String sm = (String)summary.invoke(null);
                System.out.printf("%s frame %d: %d image iterations  %s  | %s%n", warm ? "warm" : "cold", f, (int)passes.invoke(null), m,
                        sm.length() > 160 ? sm.substring(0, 160) : sm);
                prev = cam;
            }
        }
        warmM.invoke(null, 0);
        nb.getMethod("offlineClose").invoke(null); nb.getMethod("close").invoke(null);
    }
}
