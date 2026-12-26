package dev.spectralgi;

import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.HeightFog;
import dev.spectralgi.api.HullTrack;
import dev.spectralgi.api.SnowCoating;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Continuous view of a recording between two adjacent game frames.
 * Terrain, material, atlas and program changes remain discrete events. */
final class FrameMotion {
    private SceneSnapshot.Section left;
    private ByteBuffer storage, blended;
    private boolean mediumTransition;

    boolean mediumTransition() { return mediumTransition; }

    FrameMotion(SceneSnapshot base) {
        for (var section : base.sections) if (FrameStream.entityKey(section.y())) remember(section);
    }

    private void remember(SceneSnapshot.Section s) {
        if (s.count() == 0) {
            if (left != null && left.x() == s.x() && left.y() == s.y() && left.z() == s.z()) left = null;
            return;
        }
        int n = 100 * s.count();
        if (n > 8 << 20) { left = null; return; }
        if (storage == null || storage.capacity() < n) storage = ByteBuffer.allocate(n).order(ByteOrder.nativeOrder());
        storage.clear().put(s.quads().duplicate().position(0).limit(n)).flip();
        left = new SceneSnapshot.Section(s.x(), s.y(), s.z(), s.count(), storage);
    }

    FrameStream.View sample(FrameStream frames, double seconds, Consumer<SceneSnapshot.Section> sink) throws IOException {
        var a = frames.advanceTo((float)seconds, s -> {
            if (FrameStream.entityKey(s.y())) remember(s);
            sink.accept(s);
        });
        mediumTransition = false;
        // Keys are stored at float precision. An exact key must neither
        // peek ahead nor re-upload a model displaced by a fraction of an ulp.
        if (a == null || (float)seconds == frames.currentTime()) return a;
        double elapsed = seconds - frames.currentTime();
        var next = frames.preview();
        if (next == null) return a;
        double dt = (double)next.time() - frames.currentTime();
        if (dt <= 0) return a;
        double u = Math.min(1, elapsed / dt);
        if (next.entity() != null && left != null) {
            var section = interpolate(next.entity(), dt, u);
            if (section != null) sink.accept(section);
        }
        return between(a, next.view(), dt, u);
    }

    // EntityCapture packs one complete set of models. Match all material
    // and UV fields and bound per-vertex motion before exposing a mesh.
    // Topology changes, teleports and model swaps wait for the next key.
    private SceneSnapshot.Section interpolate(SceneSnapshot.Section right, double dt, double u) {
        if (left.count() != right.count()) return null;
        ByteBuffer a = left.quads(), b = right.quads();
        int bytes = 100 * left.count();
        if (blended == null || blended.capacity() < bytes)
            blended = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        var out = blended.clear().limit(bytes);
        double dx = 16. * (right.x() - (double)left.x());
        double dy = 16. * (right.y() - (double)left.y());
        double dz = 16. * (right.z() - (double)left.z());
        double max = Math.min(8, .35 + 48 * dt);
        for (int i = 0; i < bytes; i += 100) {
            if (a.getInt(i+96) != b.getInt(i+96)) return null;
            for (int j = i; j < i + 96; j += 24) {
                if (a.getLong(j+12) != b.getLong(j+12)) return null;
                double x = dx + b.getFloat(j) - a.getFloat(j);
                double y = dy + b.getFloat(j+4) - a.getFloat(j+4);
                double z = dz + b.getFloat(j+8) - a.getFloat(j+8);
                if (!(x*x + y*y + z*z <= max*max)) return null;
                out.putFloat((float)(a.getFloat(j) + u*x));
                out.putFloat((float)(a.getFloat(j+4) + u*y));
                out.putFloat((float)(a.getFloat(j+8) + u*z));
                out.putLong(a.getLong(j+12)).putInt(a.getInt(j+20));
            }
            out.putInt(a.getInt(i+96));
        }
        return new SceneSnapshot.Section(left.x(), left.y(), left.z(), left.count(), out.flip());
    }

    private static float mix(float a, float b, double u) { return (float)((1-u)*a + u*b); }

    private static float dot(float[] a, int i, float[] b, int j) {
        return a[i]*b[j] + a[i+1]*b[j+1] + a[i+2]*b[j+2];
    }

    private static boolean normalize(float[] a, int i) {
        double len = Math.sqrt(dot(a,i,a,i));
        if (!(len > 1e-6)) return false;
        for (int j = i; j < i + 3; j++) a[j] /= len;
        return true;
    }

    private static boolean axes(float[] c, float[] b, double u) {
        if (dot(c,3,b,3) <= 0 || dot(c,6,b,6) <= 0) return false;
        for (int i = 3; i < 12; i++) c[i] = mix(c[i],b[i],u);
        // Preserve handedness, even for a rolled camera.
        for (int i = 3; i < 12; i += 3) {
            for (int j = 3; j < i; j += 3) {
                float d = dot(c,i,c,j);
                for (int k = 0; k < 3; k++) c[i+k] -= d*c[j+k];
            }
            if (!normalize(c,i)) return false;
        }
        return true;
    }

    private static final int[] LIGHT = {17,20,21,22,24,25,26,27,28,29,31};
    private static final int[] WEATHER = {33,35,37,38,39,40,41,42,43,44,45,46,47,56};

    static double clockDelta(float start, float end) {
        double delta = (double)end - start;
        if (delta < -43200) return delta + 86400;
        if (delta > 43200) return delta - 86400;
        return delta;
    }

    private FrameStream.View between(FrameStream.View left, FrameStream.View right, double dt, double u) {
        float[] a = left.camera(), b = right.camera(), c = a.clone();
        double ox = right.originX() - left.originX(), oz = right.originZ() - left.originZ();
        double dx = ox + b[0] - a[0], dy = (double)b[1] - a[1], dz = oz + b[2] - a[2];
        double max = Math.min(64, 1 + 96 * dt);
        if (dx*dx + dy*dy + dz*dz <= max*max && axes(c,b,u)) {
            mediumTransition = (a[19] > .5f) != (b[19] > .5f);
            c[0] += dx*u;
            c[1] += dy*u;
            c[2] += dz*u;
            c[12] = mix(a[12],b[12],u);
        } else System.arraycopy(a,0,c,0,13);
        if (dot(a,14,b,14) > 0) {
            for (int i=14;i<17;i++) c[i] = mix(a[i],b[i],u);
            normalize(c,14);
        }
        for (int i : LIGHT) c[i] = mix(a[i],b[i],u);
        if (a[18] >= 0 && b[18] >= 0) {
            double clock = clockDelta(a[18], b[18]);
            c[18] = (float)((86400. + a[18] + u*clock) % 86400.);
        }
        if (a.length >= Environment.FLOATS && b.length >= Environment.FLOATS) {
            for (int i : WEATHER) c[i] = mix(a[i],b[i],u);
            c[36] += u * Math.IEEEremainder((double)b[36]-a[36],2*Math.PI);
            c = events(a,b,c,ox,oz,u,dt);
        }
        return new FrameStream.View(c,left.originX(),left.originZ(),mix(left.exposure(),right.exposure(),u));
    }

    // Both endpoints use the recorded floating origin. A stable list
    // gives each puff a track by index. New groups and jumps are cuts.
    private static void volumes(Environment start, Environment end, Environment out,
                            double ox, double oz, double u, double dt) {
        HeightFog a = start.heightFog(), b = end.heightFog();
        if (a != null && b != null && !a.equals(b))
            out.heightFog(new HeightFog(mix(a.extinction(), b.extinction(), u), mix(a.baseY(), b.baseY(), u),
                    mix(a.falloff(), b.falloff(), u), mix(a.anisotropy(), b.anisotropy(), u)));
        var clouds = start.fogVolumes();
        if (!clouds.isEmpty()) out.fogVolumes(blend(clouds, end.fogVolumes(), ox, oz, u, dt));
        BubbleField p = start.bubbles(), q = end.bubbles();
        // A disabled automatic field has zero gain and needs no header
        // in the recording. Interpolate that endpoint as well.
        if (p.active() || q.active()) {
            out.bubbles(new BubbleField(mix(p.falls(), q.falls(), u), mix(p.wake(), q.wake(), u),
                    blend(p.volumes(), q.volumes(), ox, oz, u, dt)));
        }
    }

    private static List<FogVolume> blend(List<FogVolume> from, List<FogVolume> to,
                                         double ox, double oz, double u, double dt) {
        if (from.isEmpty() || from.size() != to.size()) return from;
        var result = new ArrayList<FogVolume>(from.size());
        double limit = Math.min(64, 1 + 96 * dt);
        for (int i = 0; i < from.size(); i++) {
            FogVolume p = from.get(i), q = to.get(i);
            double dx = ox + q.x() - p.x(), dy = (double)q.y() - p.y(), dz = oz + q.z() - p.z();
            if (dx*dx + dy*dy + dz*dz > limit*limit) result.add(p);
            else result.add(new FogVolume((float)(p.x() + u*dx), mix(p.y(), q.y(), u), (float)(p.z() + u*dz),
                    mix(p.radiusX(), q.radiusX(), u), mix(p.radiusY(), q.radiusY(), u),
                    mix(p.radiusZ(), q.radiusZ(), u), mix(p.extinction(), q.extinction(), u)));
        }
        return result;
    }

    private static float[] events(float[] a, float[] b, float[] c, double ox, double oz, double u, double dt) {
        Environment start = Environment.from(a), end = Environment.from(b);
        double x = start.cloudDisplacementX(), z = start.cloudDisplacementZ();
        double dx = end.cloudDisplacementX() - x, dz = end.cloudDisplacementZ() - z;
        Environment out = Environment.from(c);
        volumes(start, end, out, ox, oz, u, dt);
        SnowCoating snow = start.snowCoating(), next = end.snowCoating();
        if (snow != null || next != null) out.snowCoating(SnowCoating.interpolate(snow, next, u));
        // Do not interpolate across a wrapped clock or a reset of wind history.
        if (dx*dx + dz*dz <= Math.pow(1+32*dt,2))
            out.cloudDisplacement(x+dx*u, z+dz*u);
        HullTrack p = start.hull(), q = end.hull();
        if (p != null && q != null && p.size() == q.size() && Math.abs(p.level()-q.level()) < .35) {
            float[] from = p.positions(), to = q.positions();
            int i = from.length-2;
            if (Math.hypot(to[i]+ox-from[i], to[i+1]+oz-from[i+1]) < Math.min(8,.35+dt*48)) {
                for (int k=0;k<from.length;k++) from[k] += u*(to[k]+(k%2==0?ox:oz)-from[k]);
                out.hull(new HullTrack(mix(p.level(),q.level(),u), mix(p.age(),q.age(),u),
                        mix(p.interval(),q.interval(),u), mix(p.strength(),q.strength(),u), from));
            }
        }
        float[] values = out.snapshot();
        // Do not pre-echo flashes or invent collisions before they occur.
        for (int i = 0; i < Math.min(Environment.MAX_IMPACTS, (int)a[63]); i++) {
            int k = 64+5*i;
            for (int j = 0; j < Math.min(Environment.MAX_IMPACTS, (int)b[63]); j++) {
                int l = 64+5*j;
                if (Math.abs(a[k]-ox-b[l]) < .002 && Math.abs(a[k+1]-b[l+1]) < .002
                        && Math.abs(a[k+2]-oz-b[l+2]) < .002 && b[l+3] >= a[k+3]
                        && Math.abs(a[k+4]-b[l+4]) < .002) {
                    values[k+3] = mix(a[k+3],b[l+3],u);
                    break;
                }
            }
        }
        return values;
    }
}
