import dev.spectralgi.NativeBridge;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * A captured scene (.sgscene) in the REAL-TIME renderer, headless: per-frame raw radiance (SPECTRALGI_READ_SAMPLE=1) with
 * a flag set A (reference: the mean of many frames) and B, A + extraFlags. Prints the per-frame relative L1 error of each
 * against the reference and the mean of B's frames / reference, whole image and per region (bias check without DLSS).
 * java --enable-native-access=ALL-UNNAMED -cp <jar> RtSnapshot.java <scene.sgscene> ['-Dflags=259'] ['-Dextra=512']
 *   ['-Dbounces=3'] ['-DrefFrames=3000'] ['-Dframes=2000'] ['-Dw=640'] ['-Dh=400']
 */
public final class RtSnapshot {
    public static void main(String[] a) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int W = Integer.getInteger("w", 640), H = Integer.getInteger("h", 400);
        int flags = Integer.getInteger("flags", 1 | 2 | 256), extra = Integer.getInteger("extra", 512), bounces = Integer.getInteger("bounces", 3);
        int refFrames = Integer.getInteger("refFrames", 3000), frames = Integer.getInteger("frames", 2000);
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
            ByteBuffer lin = ByteBuffer.allocateDirect(W * H * 16).order(ByteOrder.nativeOrder());
            float[] ref = new float[W * H * 4], o = new float[W * H * 4];
            for (int f = 0; f < 64; ++f) NativeBridge.render(0, W, H, camera, flags, bounces, 0);   // settle (light grid, cache)
            for (int f = 0; f < refFrames; ++f) {
                NativeBridge.render(0, W, H, camera, flags, bounces, 0); NativeBridge.readLinear(lin);
                lin.asFloatBuffer().get(o);
                for (int i = 0; i < o.length; ++i) ref[i] += o[i] / refFrames;
            }
            for (int pass = 0; pass < 2; ++pass) {
                int fl = pass == 0 ? flags : flags | extra;
                for (int f = 0; f < 64; ++f) NativeBridge.render(0, W, H, camera, fl, bounces, 0);
                float[] mean = new float[W * H * 4]; double l1 = 0;
                for (int f = 0; f < frames; ++f) {
                    NativeBridge.render(0, W, H, camera, fl, bounces, 0); NativeBridge.readLinear(lin);
                    lin.asFloatBuffer().get(o);
                    double d = 0, t = 0;
                    for (int i = 0; i < o.length; ++i) if ((i & 3) != 3) { mean[i] += o[i] / frames; d += Math.abs(o[i] - ref[i]); t += ref[i]; }
                    l1 += d / Math.max(1e-30, t) / frames;
                }
                double sm = 0, sr = 0;
                for (int i = 0; i < o.length; ++i) if ((i & 3) != 3) { sm += mean[i]; sr += ref[i]; }
                StringBuilder reg = new StringBuilder();
                for (int ry = 0; ry < 4; ++ry) {
                    reg.append("\n   ");
                    for (int rx = 0; rx < 4; ++rx) {
                        double a1 = 0, b1 = 0;
                        for (int y = ry * H / 4; y < (ry + 1) * H / 4; ++y) for (int x = rx * W / 4; x < (rx + 1) * W / 4; ++x)
                            for (int c = 0; c < 3; ++c) { a1 += mean[4 * (y * W + x) + c]; b1 += ref[4 * (y * W + x) + c]; }
                        reg.append(String.format("%7.4f", a1 / Math.max(1e-30, b1)));
                    }
                }
                System.out.printf("flags %d: per-frame rel. L1 %.4f; mean of %d frames / reference %.4f; regions:%s%n", fl, l1, frames, sm / sr, reg);
            }
        } finally { NativeBridge.close(); }
    }
}
