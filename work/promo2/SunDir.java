import java.lang.reflect.*;
import java.nio.file.Path;

/** Prints the camera position, forward vector and the sun direction (camera block C_SUN = 14..16) of snapshots. */
public final class SunDir {
    public static void main(String[] a) throws Exception {
        Class<?> ss = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = ss.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        for (String f : a) {
            Object s = load.invoke(null, Path.of(f));
            Field cf = ss.getDeclaredField("camera"); cf.setAccessible(true);
            float[] c = (float[])cf.get(s);
            double sx = c[14], sy = c[15], sz = c[16], n = Math.sqrt(sx * sx + sy * sy + sz * sz);
            System.out.printf(java.util.Locale.ROOT, "%s: cam (%.2f %.2f %.2f) fwd (%.3f %.3f %.3f) toSun (%.3f %.3f %.3f) elevation %.1f deg, azimuth atan2(x,z) %.1f deg%n",
                    Path.of(f).getFileName(), c[0], c[1], c[2], c[3], c[4], c[5], sx / n, sy / n, sz / n,
                    Math.toDegrees(Math.asin(sy / n)), Math.toDegrees(Math.atan2(sx, sz)));
        }
    }
}
