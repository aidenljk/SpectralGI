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
 * java --enable-native-access=ALL-UNNAMED -cp <jar> RtTime.java <scene> ['-Dflags=137'] ['-Dbounces=12'] ['-Dframes=300']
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
        final int OW = 2560, OH = 1600;
        camera[13] = (float) OW / OH;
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
            int w = 853, h = 533;
            if (mode >= 0) { int[] size = NativeBridge.dlss(OW, OH, mode); w = size[0]; h = size[1]; }
            double[] ms = new double[frames];
            for (int f = 0; f < frames; ++f) { camera[18] += 1f / 60; ms[f] = NativeBridge.render(0, w, h, camera, flags, bounces, 0); }
            double[] tail = Arrays.copyOfRange(ms, frames / 3, frames);
            Arrays.sort(tail);
            System.out.printf("flags %d bounces %d %dx%d: GPU ms median %.3f p90 %.3f%n", flags, bounces, w, h, tail[tail.length / 2], tail[tail.length * 9 / 10]);
        } finally { NativeBridge.close(); }
    }
}
