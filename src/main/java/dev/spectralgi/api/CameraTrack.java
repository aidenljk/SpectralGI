package dev.spectralgi.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable camera motion in absolute block metres, seconds and degrees.
 * Minecraft convention: yaw 0 looks towards +Z, positive pitch looks down.
 * Positive roll rotates camera right towards camera up. A key controls
 * vertical field of view. The aspect ratio remains the caller's choice.
 */
public final class CameraTrack {
    public enum Curve { CATMULL, SMOOTH, LINEAR, HOLD }
    public record Key(double time, double x, double y, double z,
                      double yaw, double pitch, double fov, double roll) {
        public Key {
            if (!(Double.isFinite(time) && time >= 0 &&
                    Math.abs(x) <= 1e8 && Math.abs(y) <= 1e8 && Math.abs(z) <= 1e8 &&
                    Math.abs(yaw) <= 1e8 && Math.abs(pitch) <= 90 && Math.abs(roll) <= 1e8 &&
                    fov > 0 && fov < 180))
                throw new IllegalArgumentException("Invalid camera time, position, angle or vertical field of view");
        }

        public Key(double time, double x, double y, double z, double yaw, double pitch, double fov) {
            this(time, x, y, z, yaw, pitch, fov, 0);
        }

        /**
         * Recover a track key from a captured perspective frame. The frame
         * stores X and Z relative to its floating origin. At the poles yaw
         * and roll have one joint degree of freedom, so preserve orientation
         * and choose zero yaw there.
         */
        public static Key fromCamera(double time, float[] camera, double originX, double originZ) {
            if (camera.length < 13) throw new IllegalArgumentException("Missing camera basis");
            double horizontal = Math.hypot(camera[3], camera[5]);
            double yaw = horizontal < 1e-8 ? 0 : Math.atan2(-camera[3], camera[5]);
            double pitch = Math.atan2(-camera[4], horizontal);
            double sx = Math.sin(yaw), cx = Math.cos(yaw);
            double sy = Math.sin(pitch), cy = Math.cos(pitch);
            // Project the recorded right vector onto the unrolled frame.
            double cos = -cx*camera[6] - sx*camera[8];
            double sin = -sx*sy*camera[6] + cy*camera[7] + cx*sy*camera[8];
            var key = new Key(time, originX+camera[0], camera[1], originZ+camera[2],
                    Math.toDegrees(yaw), Math.toDegrees(pitch), Math.toDegrees(2*Math.atan(camera[12])),
                    Math.toDegrees(Math.atan2(sin, cos)));
            float[] basis = new float[13];
            key.apply(basis, originX, originZ);
            for (int i=3; i<12; i++)
                if (!(Math.abs(basis[i]-camera[i]) < .0005f))
                    throw new IllegalArgumentException("Expected an orthonormal camera frame");
            return key;
        }

        /** A line accepted by CameraTrack.parse. */
        public String line() {
            return time + " " + x + " " + y + " " + z + " " + yaw + " " + pitch + " " + fov
                    + (roll == 0 ? "" : " " + roll);
        }

        /** Replace only the pose and FOV of an owned camera block. */
        public void apply(float[] camera, double originX, double originZ) {
            if (camera.length < 13 || !(Math.abs(x-originX) <= 1e8 && Math.abs(z-originZ) <= 1e8))
                throw new IllegalArgumentException("Invalid camera origin or block length");
            camera[0]=(float)(x-originX); camera[1]=(float)y; camera[2]=(float)(z-originZ);
            double a=Math.toRadians(yaw), b=Math.toRadians(pitch), r=Math.toRadians(roll);
            double sx=Math.sin(a), cx=Math.cos(a), sy=Math.sin(b), cy=Math.cos(b);
            double s=Math.sin(r), c=Math.cos(r);
            camera[3]=(float)(-sx*cy); camera[4]=(float)-sy; camera[5]=(float)(cx*cy);
            camera[6]=(float)(-cx*c-sx*sy*s); camera[7]=(float)(cy*s); camera[8]=(float)(-sx*c+cx*sy*s);
            camera[9]=(float)(cx*s-sx*sy*c); camera[10]=(float)(cy*c); camera[11]=(float)(sx*s+cx*sy*c);
            camera[12]=(float)Math.tan(Math.toRadians(fov)*.5);
        }
    }

    public static final CameraTrack EMPTY = new CameraTrack(Curve.CATMULL, List.of());
    private final Curve curve;
    private final List<Key> keys;

    public CameraTrack(Curve curve, List<Key> input) {
        this.curve = Objects.requireNonNull(curve);
        var sorted = new ArrayList<>(input);
        sorted.sort(Comparator.comparingDouble(Key::time));
        for (int i=1;i<sorted.size();++i)
            if (sorted.get(i).time() <= sorted.get(i-1).time())
                throw new IllegalArgumentException("Duplicate camera time " + sorted.get(i).time());
        keys = List.copyOf(sorted);
    }

    public static CameraTrack load(Path file) throws IOException {
        try { return parse(Files.readString(file)); }
        catch (IllegalArgumentException e) { throw new IOException(file + " " + e.getMessage(), e); }
    }

    /** Parses time x y z yaw pitch fov [roll]. A leading curve declaration
     * is optional. Seven-column legacy files default to Catmull-Rom. */
    public static CameraTrack parse(String text) {
        ArrayList<Key> result = new ArrayList<>();
        Curve mode = null;
        int line = 0;
        for (String raw : text.split("\\R")) {
            ++line;
            if (line == 1 && raw.startsWith("\uFEFF")) raw = raw.substring(1);
            int hash = raw.indexOf('#');
            String data = (hash < 0 ? raw : raw.substring(0,hash)).trim();
            if (data.isEmpty()) continue;
            String[] f = data.split("\\s+");
            try {
                if (f[0].equals("curve") && f.length == 2 && result.isEmpty() && mode == null) {
                    mode = Curve.valueOf(f[1].toUpperCase(Locale.ROOT));
                    continue;
                }
                if (f.length != 7 && f.length != 8)
                    throw new IllegalArgumentException("Expected time x y z yaw pitch fov [roll]");
                double[] p = new double[8];
                for (int i=0;i<f.length;i++) p[i] = Double.parseDouble(f[i]);
                result.add(new Key(p[0],p[1],p[2],p[3],p[4],p[5],p[6],p[7]));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Camera line " + line + " " + e.getMessage(), e);
            }
        }
        return new CameraTrack(mode == null ? Curve.CATMULL : mode, result);
    }

    public List<Key> keys() { return keys; }
    public Curve curve() { return curve; }
    public boolean active() { return !keys.isEmpty(); }
    public double duration() { return active() ? keys.getLast().time() : 0; }

    public String source() {
        StringBuilder s = new StringBuilder("# seconds x y z yaw pitch fov [roll]\n");
        if (curve != Curve.CATMULL) s.append("curve ").append(curve.name().toLowerCase(Locale.ROOT)).append('\n');
        for (var k : keys) s.append(k.line()).append('\n');
        return s.toString();
    }

    /** Evaluate in logarithmic time. A fixed camera or an endpoint is held. */
    public Key at(double time) {
        if (!active()) throw new IllegalStateException("Empty camera track");
        if (!Double.isFinite(time)) throw new IllegalArgumentException("Nonfinite camera time");
        if (time <= keys.getFirst().time) return keys.getFirst();
        if (time >= duration()) return keys.getLast();
        int lo=0, hi=keys.size()-1;
        while (hi-lo>1) {
            int mid=(lo+hi)>>>1;
            if (keys.get(mid).time <= time) lo=mid; else hi=mid;
        }
        Key b=keys.get(lo), c=keys.get(hi);
        if (time == b.time || curve == Curve.HOLD) return b;
        Key a=keys.get(Math.max(0,lo-1)), d=keys.get(Math.min(keys.size()-1,hi+1));
        var span = new Span(curve, (time-b.time)/(c.time-b.time), b.time-a.time, c.time-b.time, d.time-c.time);
        return new Key(time,span.value(a.x,b.x,c.x,d.x),span.value(a.y,b.y,c.y,d.y),
                span.value(a.z,b.z,c.z,d.z),span.angle(a.yaw,b.yaw,c.yaw,d.yaw),
                Math.clamp(span.value(a.pitch,b.pitch,c.pitch,d.pitch),-90.,90.),
                Math.clamp(span.value(a.fov,b.fov,c.fov,d.fov),.001,179.999),
                span.angle(a.roll,b.roll,c.roll,d.roll));
    }

    private record Span(Curve curve, double t, double before, double width, double after) {
        // Weighted harmonic mean of secants in seconds. A hold or
        // reversal has a horizontal tangent. Linear motion stays linear
        // even with unequal key spacing.
        static double slope(double left, double right, double h0, double h1) {
            if (h0 == 0) return right/h1;
            if (h1 == 0) return left/h0;
            if (left*right <= 0) return 0;
            double w0=2*h1+h0, w1=h1+2*h0;
            return (w0+w1)/(w0*h0/left+w1*h1/right);
        }
        double value(double a,double b,double c,double d) {
            double delta=c-b;
            if (curve == Curve.LINEAR) return b+t*delta;
            double left = curve == Curve.SMOOTH ? width*slope(b-a,delta,before,width) : .5*(c-a);
            double right = curve == Curve.SMOOTH ? width*slope(delta,d-c,width,after) : .5*(d-b);
            return b+t*(left+t*(3*delta-2*left-right+t*(left+right-2*delta)));
        }
        double angle(double a,double b,double c,double d) {
            double end=b+wrap(c-b);
            return value(b+wrap(a-b),b,end,end+wrap(d-c));
        }
        static double wrap(double a) {
            double v=((a+180)%360+360)%360-180;
            return v == -180 ? 180 : v;
        }
    }
}
