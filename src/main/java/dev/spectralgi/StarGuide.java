package dev.spectralgi;

import dev.spectralgi.api.Environment;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * A sparse pinhole response for the direct stellar field. Remove it from
 * the denoiser input and restore it to the result. Never edit the accumulated
 * film, the saved EXR pixels or either surface guide.
 *
 * The native renderer supplies one record per visible catalogue direction
 * after cloud attenuation. The film shift is already included in x,y.
 */
final class StarGuide {
    private static final int MAGIC = 0x53475354, VERSION = 1, STRIDE = 8;
    private static final int MAX_POINTS = 65536;
    private final int w, h;
    private final float[] points; // filter radius, then (x,y,xx,xy,yy,r,g,b)

    private StarGuide(int w, int h, float[] points) {
        this.w = w;
        this.h = h;
        this.points = points;
    }

    /** Camera must own the prepared offline renderer. */
    static StarGuide capture(int w, int h, float[] camera) {
        if (!Environment.hasStellarSky(camera)) return null;
        float[] data = NativeBridge.offlineStarGuide();
        return data == null ? null : new StarGuide(w, h, data);
    }

    /** Overlay visible directions from each exposure time with the same
     * weights as the raw film. A dense field falls back to ordinary
     * denoising. No stellar energy is removed from the raw film. */
    static StarGuide average(java.util.List<StarGuide> guides, int samples) {
        if (guides.isEmpty()) return null;
        StarGuide first = guides.getFirst();
        int n = 1;
        for (var guide : guides) {
            n += guide.points.length-1;
            if (guide.w != first.w || guide.h != first.h || guide.points[0] != first.points[0]
                    || n > 1 + MAX_POINTS*STRIDE) return null;
        }
        float[] all = new float[n];
        all[0] = first.points[0];
        int p = 1;
        for (var guide : guides) {
            System.arraycopy(guide.points,1,all,p,guide.points.length-1);
            p += guide.points.length-1;
        }
        for (int i = 1; i < n; i += STRIDE)
            for (int k = 5; k < STRIDE; k++) all[i+k] /= samples;
        return new StarGuide(first.w,first.h,all);
    }

    static Path companion(Path film) {
        String name = film.getFileName().toString();
        int i = name.lastIndexOf('.');
        return film.resolveSibling((i > 0 ? name.substring(0,i) : name) + ".sgstars");
    }

    void write(Path film, float[] beauty) throws IOException {
        RenderIO.replace(companion(film), false, out -> {
            out.writeInt(MAGIC); out.writeInt(VERSION);
            out.writeInt(w); out.writeInt(h);
            out.writeInt(Arrays.hashCode(beauty)); // a stale sidecar must not light a new frame
            out.writeInt(Arrays.hashCode(points));
            out.writeInt(points.length);
            for (float x : points) out.writeFloat(x);
        });
    }

    static StarGuide read(Path film, FilmImage image) throws IOException {
        Path file = companion(film);
        if (!Files.isRegularFile(file)) return null;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION) throw new IOException("Invalid stellar guide");
            int w = in.readInt(), h = in.readInt();
            if (w != image.width() || h != image.height() || in.readInt() != Arrays.hashCode(image.pixels())) return null;
            int checksum = in.readInt(), length = in.readInt();
            if (length <= 1 || length > 1 + MAX_POINTS*STRIDE || (length-1) % STRIDE != 0)
                throw new IOException("Invalid stellar guide size");
            float[] data = new float[length];
            for (int i = 0; i < length; i++) {
                data[i] = in.readFloat();
                if (!Float.isFinite(data[i])) throw new IOException("Invalid stellar guide value");
            }
            if (data[0] < .5f || data[0] > 8 || checksum != Arrays.hashCode(data) || in.read() != -1)
                throw new IOException("Corrupt stellar guide");
            return new StarGuide(w, h, data);
        }
    }

    /** Store only affected RGB triples. Overlapping sources add linearly. */
    static final class Footprint {
        private int[] offsets = new int[1024];
        private float[] light = new float[3*offsets.length];
        private int count;

        void add(int index, double weight, float[] source, int base) {
            if (count == offsets.length) {
                offsets = Arrays.copyOf(offsets, 2*count);
                light = Arrays.copyOf(light, 6*count);
            }
            offsets[count] = index;
            for (int k = 0; k < 3; k++) light[3*count+k] = (float)(weight*source[base+k]);
            count++;
        }

        void remove(FloatBuffer input) {
            for (int i = 0; i < count; i++) for (int k = 0; k < 3; k++) {
                int j = offsets[i]+k;
                input.put(j, input.get(j)-light[3*i+k]);
            }
        }

        void restore(float[] result) {
            for (int i = 0; i < count; i++) for (int k = 0; k < 3; k++)
                result[offsets[i]+k] += light[3*i+k];
        }
    }

    Footprint project(float[] albedo, float[] normal) {
        var result = new Footprint();
        double radius = points[0];
        int budget = 2_000_000;
        for (int i = 1; i < points.length; i += STRIDE) {
            double x = points[i], y = points[i+1];
            double a = points[i+2], b = points[i+3], c = points[i+4], det = a*c-b*b;
            if (!(a > 0 && c > 0 && det > 0)) continue;
            double rx = radius+4*Math.sqrt(c/det), ry = radius+4*Math.sqrt(a/det);
            if (Math.max(rx,ry) > 25 || x < -rx || y < -ry || x >= w+rx || y >= h+ry) continue;
            if (!(points[i+6] > 0) || Math.abs(points[i+5]) > 100 || points[i+6] > 100 ||
                    Math.abs(points[i+7]) > 100) continue;
            int x0 = Math.max(0,(int)Math.ceil(x-rx-.5)), x1 = Math.min(w-1,(int)(x+rx-.5));
            int y0 = Math.max(0,(int)Math.ceil(y-ry-.5)), y1 = Math.min(h-1,(int)(y+ry-.5));
            budget -= (x1-x0+1)*(y1-y0+1);
            if (budget < 0) return null;
            for (int v = y0; v <= y1; v++) for (int u = x0; u <= x1; u++) {
                int p = 3*(v*w+u);
                // A mixed edge, glass or a reflection belongs to the
                // regular surface reconstruction, including black materials.
                if (occupied(albedo,p) || occupied(normal,p)) continue;
                double weight = integrate(u+.5-x, v+.5-y, a,b,c,radius);
                if (weight > 0) result.add(p, weight, points, i+5);
            }
        }
        return result.count == 0 ? null : result;
    }

    private static boolean occupied(float[] guide, int offset) {
        return guide[offset] != 0 || guide[offset+1] != 0 || guide[offset+2] != 0;
    }

    // Integrate the product over the intersection of a four-sigma stellar
    // ellipse with the film's box or truncated Gaussian disk. Restricting
    // both axes to the overlap preserves even subpixel point sources.
    private static double integrate(double dx, double dy, double a, double b, double c, double radius) {
        final int steps = 16;
        double q = c-b*b/a, extent = 4/Math.sqrt(q);
        double bottom = Math.max(-radius,-extent-dy), top = Math.min(radius,extent-dy);
        if (top <= bottom) return 0;
        boolean disk = radius > .5;
        double filter = disk ? 2/(radius*radius) : 0;
        double dyStep = (top-bottom)/steps, sum = 0;
        for (int j = 0; j < steps; j++) {
            double v = bottom+(j+.5)*dyStep, y = v+dy;
            double side = disk ? Math.sqrt(Math.max(0,radius*radius-v*v)) : radius;
            double r2 = q*y*y, center = -dx-b*y/a;
            double span = Math.sqrt(Math.max(0,(16-r2)/a));
            double lo = Math.max(-side,center-span), hi = Math.min(side,center+span);
            if (hi <= lo) continue;
            double dxStep = (hi-lo)/steps, row = 0;
            for (int k = 0; k < steps; k++) {
                double u = lo+(k+.5)*dxStep, x = u-center;
                row += Math.exp(-.5*a*x*x-filter*u*u);
            }
            sum += row*dxStep*Math.exp(-.5*r2-filter*v*v);
        }
        return sum*dyStep*(disk ? filter/(Math.PI*(1-Math.exp(-2))) : 1);
    }
}
