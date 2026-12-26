package dev.spectralgi;

import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.SpectralIntegrator;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.Objects;

/** Adapts one Java sample pass to the queue's bottom-up sums and second moments. */
final class IntegratorFilm implements AutoCloseable {
    // One full tile fits in a ray batch. All direct buffers are reused on subsequent passes.
    private static final int SIDE = 256;
    private final SpectralIntegrator.Session session;
    private final int width, height;
    private final float[] rgb, albedo, normal, depth;
    private final FloatBuffer sums, squares, albedos, normals, motion;

    IntegratorFilm(RayScene rays, OfflineSettings s, RenderCheckpoint cp, SpectralIntegrator.Frame frame)
            throws IOException {
        int w = frame.width(), h = frame.height();
        width = w;
        height = h;
        int size = Math.min(SIDE, w) * Math.min(SIDE, h);
        if (size > RayBatch.MAX_RAYS) throw new AssertionError("Tile exceeds ray batch");
        rgb = new float[size * 3];
        albedo = new float[size * 3];
        normal = new float[size * 3];
        depth = new float[size];
        if (cp.sum == null) {
            cp.sum = RenderQueue.direct(w, h);
            cp.sq = RenderQueue.direct(w, h);
            cp.alb = RenderQueue.direct(w, h);
            cp.nor = RenderQueue.direct(w, h);
            cp.motion = RenderQueue.direct(w, h);
        }
        sums = cp.sum.asFloatBuffer();
        squares = cp.sq.asFloatBuffer();
        albedos = cp.alb.asFloatBuffer();
        normals = cp.nor.asFloatBuffer();
        motion = cp.motion.asFloatBuffer();
        var provider = IntegratorProviders.require(s.provider).provider();
        session = Objects.requireNonNull(provider.open(rays, frame), "Integrator returned no session");
    }

    boolean pass(int pass, java.util.function.BooleanSupplier cancel) throws IOException {
        for (int y = 0; y < height; y += SIDE) for (int x = 0; x < width; x += SIDE) {
            if (cancel.getAsBoolean()) return false;
            int w = Math.min(SIDE, width - x), h = Math.min(SIDE, height - y);
            Arrays.fill(rgb, 0, w*h*3, Float.NaN);
            Arrays.fill(albedo, 0, w*h*3, 0);
            Arrays.fill(normal, 0, w*h*3, 0);
            Arrays.fill(depth, 0, w*h, 0);
            session.render(new SpectralIntegrator.Tile(x, y, w, h, pass, rgb, albedo, normal, depth));
            for (int j = 0; j < h; ++j) for (int i = 0; i < w; ++i) {
                int index = j*w+i, out = ((y+j)*width+x+i)*4;
                if (!(depth[index] >= 0 && Float.isFinite(depth[index]))) invalid(x+i, y+j, pass);
                for (int c = 0; c < 3; ++c) {
                    int p = index*3+c, q = out+c;
                    float v = rgb[p], a = albedo[p], n = normal[p];
                    float total = sums.get(q)+v, square = squares.get(q)+v*v;
                    float al = albedos.get(q)+a, no = normals.get(q)+n;
                    if (!Float.isFinite(total) || !Float.isFinite(square) || !Float.isFinite(al) ||
                            !Float.isFinite(no)) invalid(x+i, y+j, pass);
                    sums.put(q, total);
                    squares.put(q, square);
                    albedos.put(q, al);
                    normals.put(q, no);
                }
                sums.put(out+3, pass+1);
                squares.put(out+3, pass+1);
                albedos.put(out+3, pass+1);
                normals.put(out+3, pass+1);
                if (pass == 0) motion.put(out+2, depth[index]);
            }
        }
        return true;
    }

    private static void invalid(int x, int y, int pass) throws IOException {
        throw new IOException("Missing or invalid sample at (" + x + ", " + y + "), pass " + pass);
    }

    @Override public void close() throws IOException { session.close(); }
}
