import java.lang.reflect.*;
import java.nio.file.*;

/**
 * Camera of a scene snapshot in world terms: block position, Minecraft yaw / pitch, vertical FOV, the time of day
 * that puts the sun where the snapshot has it (inverting the overworld sky angle), medium, size, exposure.
 * java -cp <jar>;. SnapInfo.java <scene.sgscene> ...
 */
public final class SnapInfo {
    static double skyAngle(double time) {                 // DimensionType.getSkyAngle (overworld)
        double d = time / 24000.0 - 0.25; d -= Math.floor(d);
        double e = 0.5 - Math.cos(d * Math.PI) / 2.0;
        return (d * 2.0 + e) / 3.0;
    }
    public static void main(String[] a) throws Exception {
        Class<?> ss = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = ss.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        for (String f : a) {
            Object s = load.invoke(null, Path.of(f));
            float[] c = (float[])ss.getField("camera").get(s);
            double ox = ss.getField("originX").getDouble(s), oz = ss.getField("originZ").getDouble(s);
            double x = ox + c[0], y = c[1], z = oz + c[2];
            double fx = c[3], fy = c[4], fz = c[5];
            // looking (almost) straight up / down the facing direction is the camera's up (down) vector
            double hx = Math.abs(fy) > .999 ? c[9] * -Math.signum(fy) : fx, hz = Math.abs(fy) > .999 ? c[11] * -Math.signum(fy) : fz;
            double yaw = Math.toDegrees(Math.atan2(-hx, hz)), pitch = Math.toDegrees(-Math.asin(Math.max(-1, Math.min(1, fy))));
            double fov = Math.toDegrees(2 * Math.atan(c[12]));
            double angle = Math.atan2(-c[14], c[15]) / (2 * Math.PI); angle -= Math.floor(angle);
            int best = 0; double err = 9;
            for (int t = 0; t < 24000; ++t) { double d = Math.abs(skyAngle(t) - angle); d = Math.min(d, 1 - d); if (d < err) { err = d; best = t; } }
            System.out.printf("%s%n  pos %.3f %.3f %.3f  yaw %.2f pitch %.2f  fovY %.2f  time %d (sky angle %.4f)  medium 0x%x  %dx%d  exposure %.3f  daylight %.3f%n",
                    f, x, y, z, yaw, pitch, fov, best, angle, ss.getField("cameraMedium").getInt(s), ss.getField("width").getInt(s),
                    ss.getField("height").getInt(s), ss.getField("exposure").getFloat(s), c[17]);
        }
    }
}
