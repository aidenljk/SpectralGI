import dev.spectralgi.NativeBridge;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** Mean raw radiance of a snapshot view in the real-time renderer under several light / flag variations (leak hunt). */
public final class DarkProbe {
    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int W = 320, H = 200, frames = Integer.getInteger("frames", 200);
        Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object s = load.invoke(null, Path.of(a[0]));
        float[] cam0 = ((float[]) sc.getField("camera").get(s)).clone();
        cam0[13] = (float) W / H;
        System.out.printf("camera sun %.3f moon %.3f eyeflag %.1f time %.1f%n", cam0[17], cam0[24], cam0[28], cam0[18]);
        NativeBridge.load();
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
        ByteBuffer lin = ByteBuffer.allocateDirect(W * H * 16).order(ByteOrder.nativeOrder());
        float[] o = new float[W * H * 4];
        String[] names = {"as captured 7|256|512", "no sun/moon", "flags 7", "flags 7|512", "flags 7|256", "flags 1", "no sun/moon flags 7", "bounces 1", "NRC 7|128|256|512", "NRC 7|128", "NRC no sun/moon"};
        for (int v = 0; v < names.length; ++v) {
            float[] cam = cam0.clone();
            int flags = 7 | 256 | 512, bounces = 12;
            if (v == 1 || v == 6) { cam[17] = 0; cam[24] = 0; }
            if (v == 2 || v == 6) flags = 7;
            if (v == 3) flags = 7 | 512;
            if (v == 4) flags = 7 | 256;
            if (v == 5) flags = 1;
            if (v == 7) bounces = 1;
            if (v == 8) flags = 7 | 128 | 256 | 512;
            if (v == 9) flags = 7 | 128;
            if (v == 10) { flags = 7 | 128 | 256 | 512; cam[17] = 0; cam[24] = 0; }
            for (int f = 0; f < (v >= 8 ? 400 : 32); ++f) NativeBridge.render(0, W, H, cam, flags, bounces, 0);
            double sum = 0, max = 0; int zero = 0;
            for (int f = 0; f < frames; ++f) {
                NativeBridge.render(0, W, H, cam, flags, bounces, 0); NativeBridge.readLinear(lin);
                lin.asFloatBuffer().get(o);
                for (int i = 0; i < W * H; ++i) {
                    double y = .2126 * o[4 * i] + .7152 * o[4 * i + 1] + .0722 * o[4 * i + 2];
                    sum += y; max = Math.max(max, y); if (y == 0) ++zero;
                }
            }
            System.out.printf("%-26s mean %.4g  max %.4g  zero %.1f%%  lights %d%n", names[v], sum / ((double) W * H * frames), max,
                    100.0 * zero / ((double) W * H * frames), NativeBridge.lightCount());
        }
        NativeBridge.close();
    }
}