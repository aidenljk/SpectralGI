import java.nio.file.*;
import java.util.*;
import java.util.function.DoubleFunction;

/**
 * Camera moves for Cinema's keyframe track (track.txt: time x y z yaw pitch fov, Catmull-Rom between keys): moves are
 * written as dense keys (every 1/8 s) of a parametric path with easing, so the spline follows the path exactly.
 * Yaw / pitch as in the game (yaw 0 looks to +z, 90 to -x; pitch > 0 looks down).
 */
final class Track {
    record Pose(double x, double y, double z, double yaw, double pitch, double fov) {
        Pose at(double nx, double ny, double nz) { return new Pose(nx, ny, nz, yaw, pitch, fov); }
    }

    /** pose at (x, y, z) looking at (tx, ty, tz) */
    static Pose look(double x, double y, double z, double tx, double ty, double tz, double fov) {
        double dx = tx - x, dy = ty - y, dz = tz - z, h = Math.sqrt(dx * dx + dz * dz);
        return new Pose(x, y, z, Math.toDegrees(Math.atan2(-dx, dz)), -Math.toDegrees(Math.atan2(dy, h)), fov);
    }

    /** smoothstep-like easing: ease = 0 linear, 1 full ease in and out */
    static double ease(double t, double ease) {
        double s = t * t * (3 - 2 * t);
        return t + (s - t) * ease;
    }

    static double lerp(double a, double b, double t) { return a + (b - a) * t; }
    static double lerpAngle(double a, double b, double t) {
        double d = ((b - a) % 360 + 540) % 360 - 180;
        return a + d * t;
    }
    static Pose lerp(Pose a, Pose b, double t) {
        return new Pose(lerp(a.x, b.x, t), lerp(a.y, b.y, t), lerp(a.z, b.z, t), lerpAngle(a.yaw, b.yaw, t), lerp(a.pitch, b.pitch, t), lerp(a.fov, b.fov, t));
    }

    final List<double[]> keys = new ArrayList<>();
    final double step = 1 / 8.0;

    /** a path over [t0, t1]; f gets the eased parameter 0..1 */
    Track path(double t0, double t1, double easing, DoubleFunction<Pose> f) {
        int n = Math.max(1, (int)Math.round((t1 - t0) / step));
        for (int i = 0; i <= n; ++i) {
            double t = t0 + (t1 - t0) * i / n;
            if (!keys.isEmpty() && t <= keys.get(keys.size() - 1)[0] + 1e-6) continue;
            Pose p = f.apply(ease((double) i / n, easing));
            double yaw = p.yaw;
            if (!keys.isEmpty()) {     // unwrapped yaw: continuous across the keys
                double prev = keys.get(keys.size() - 1)[4];
                yaw = prev + ((((yaw - prev) % 360) + 540) % 360 - 180);
            }
            keys.add(new double[]{t, p.x, p.y, p.z, yaw, p.pitch, p.fov});
        }
        return this;
    }

    /** straight move between two poses */
    Track move(double t0, double t1, double easing, Pose a, Pose b) { return path(t0, t1, easing, u -> lerp(a, b, u)); }

    /** camera moving from a to b while looking at a target moving from ta to tb */
    Track moveLooking(double t0, double t1, double easing, double[] a, double[] b, double[] ta, double[] tb, double fov0, double fov1) {
        return path(t0, t1, easing, u -> look(lerp(a[0], b[0], u), lerp(a[1], b[1], u), lerp(a[2], b[2], u),
                lerp(ta[0], tb[0], u), lerp(ta[1], tb[1], u), lerp(ta[2], tb[2], u), lerp(fov0, fov1, u)));
    }

    /** orbit around (cx, cy, cz): angle (degrees, 0 = +z side) from a0 to a1, radius r0 -> r1, height h0 -> h1 above cy */
    Track orbit(double t0, double t1, double easing, double cx, double cy, double cz, double a0, double a1, double r0, double r1,
                double h0, double h1, double lookY, double fov) {
        return path(t0, t1, easing, u -> {
            double a = Math.toRadians(lerp(a0, a1, u)), r = lerp(r0, r1, u);
            return look(cx + r * Math.sin(a), cy + lerp(h0, h1, u), cz + r * Math.cos(a), cx, lookY, cz, fov);
        });
    }

    double duration() { return keys.isEmpty() ? 0 : keys.get(keys.size() - 1)[0]; }
    Pose poseAt(double t) {
        double[] best = keys.get(0);
        for (double[] k : keys) if (Math.abs(k[0] - t) < Math.abs(best[0] - t)) best = k;
        return new Pose(best[1], best[2], best[3], best[4], best[5], best[6]);
    }

    void write(Path file, String comment) throws Exception {
        StringBuilder b = new StringBuilder("# time x y z yaw pitch fov (Catmull-Rom): ").append(comment).append('\n');
        for (double[] k : keys) b.append(String.format(Locale.ROOT, "%.4f %.5f %.5f %.5f %.4f %.4f %.4f%n", k[0], k[1], k[2], k[3], k[4], k[5], k[6]));
        Files.writeString(file, b.toString());
    }
}
