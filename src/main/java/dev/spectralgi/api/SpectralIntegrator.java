package dev.spectralgi.api;

import java.io.IOException;

/**
 * A trusted, locally installed spectral estimator. An implementation is
 * discovered via the Fabric "spectralgi:integrator" entrypoint or by
 * ServiceLoader when explicitly selected in a headless photo or cinema command.
 *
 * One invocation writes one finite, scene-linear estimate per pixel in a
 * tile. Successive passes are accumulated by the host. Derive random
 * streams from (seed, pixel, pass) so resuming at any pass gives the same
 * sequence. Keep scene-dependent state in the session, never the provider.
 */
public interface SpectralIntegrator {
    /** Stable, namespaced identifier, e.g. "example:monochrome". */
    String id();

    /** Change this whenever the estimator, its settings or its sample sequence changes. */
    String revision();

    /** Opt in when the estimator samples the aperture and uses the sampled origin. */
    default boolean supportsLens() { return false; }

    /**
     * The host owns the scene and closes it after the session. Each movie
     * frame opens one session per shutter sample. Frames may be skipped when resuming. The
     * camera, medium, environment and geometry already reflect the recording.
     */
    Session open(RayScene scene, Frame frame) throws IOException;

    /**
     * All dimensions refer to the delivered image, in pixels. Frames are
     * zero-based. A still has frameCount=1 and fps=0. The host separates
     * seeds by time sample. Include frameIndex for decorrelated noise across frames.
     * seconds() is the actual sampling instant. frameSeconds() is the frame centre.
     * Film shifts are in pixels. Both sampling helpers apply them once.
     */
    record Frame(int width, int height, int seed, float filterRadius, Lens lens,
                 int frameIndex, int frameCount, int fps, float filmShiftX, float filmShiftY,
                 Shutter shutter, int timeSample) {
        public Frame {
            if (shutter == null || timeSample < 0 || timeSample >= shutter.samples()
                    || (fps == 0 && shutter.active())) throw new IllegalArgumentException("Invalid temporal sample");
            if (frameIndex < 0 || frameIndex >= frameCount || fps < 0 || fps == 0 && frameCount != 1)
                throw new IllegalArgumentException("Invalid frame timing");
            if (!(Math.abs(filmShiftX) <= .5f && Math.abs(filmShiftY) <= .5f))
                throw new IllegalArgumentException("Invalid frame jitter");
        }

        public boolean cinema() { return fps > 0; }
        public double seconds() { return cinema() ? shutter.seconds(frameIndex,frameCount,fps,timeSample) : 0; }
        public double frameSeconds() { return cinema() ? frameIndex / (double)fps : 0; }

        public Frame(int width, int height, int seed, float filterRadius, Lens lens,
                     int frameIndex, int frameCount, int fps, float filmShiftX, float filmShiftY) {
            this(width, height, seed, filterRadius, lens, frameIndex, frameCount, fps, filmShiftX, filmShiftY,
                    Shutter.INSTANT, 0);
        }

        public Frame(int width, int height, int seed, float filterRadius, Lens lens) {
            this(width, height, seed, filterRadius, lens, 0, 1, 0, 0, 0);
        }

        public Frame(int width, int height, int seed, float filterRadius) {
            this(width, height, seed, filterRadius, Lens.PINHOLE);
        }

        /** Stable across tiling, batching and checkpoint boundaries. */
        public SampleSequence samples(int x, int y, int pass) {
            if (x < 0 || x >= width || y < 0 || y >= height)
                throw new IllegalArgumentException("Pixel outside the frame");
            return new SampleSequence(y * width + x, seed, pass);
        }

        /** Compute the physical camera ray from a point shared by the packet. */
        public Lens.Ray ray(RayScene scene, int x, int y, SampleSequence point) {
            return ray(scene, x, y, point.value(SampleSequence.FILM_X), point.value(SampleSequence.FILM_Y),
                    lens.enabled() ? point.value(SampleSequence.PUPIL_U) : 0,
                    lens.enabled() ? point.value(SampleSequence.PUPIL_V) : 0);
        }

        /**
         * Match the native pixel filter with two independent uniform
         * variates in [0,1). Exact inverse CDF for the truncated 2-D
         * Gaussian avoids rejection and consumes a fixed two dimensions.
         */
        public RayBatch.Vec3 direction(RayScene scene, int x, int y, double u, double v) {
            return filtered(scene, x, y, u, v, Lens.PINHOLE, 0, 0).direction();
        }

        /** Importance-sample the pixel filter and lens. Use a common ray for a wavelength packet. */
        public Lens.Ray ray(RayScene scene, int x, int y, double u, double v, double pupilU, double pupilV) {
            return filtered(scene, x, y, u, v, lens, pupilU, pupilV);
        }

        private Lens.Ray filtered(RayScene scene, int x, int y, double u, double v, Lens optics,
                                  double pupilU, double pupilV) {
            double a = x + u, b = y + v;
            if (filterRadius > .5f) {
                double r = .5 * filterRadius * Math.sqrt(-2 * Math.log1p(-u * (1 - Math.exp(-2))));
                double phi = 2 * Math.PI * v;
                a = x + .5 + r * Math.cos(phi);
                b = y + .5 + r * Math.sin(phi);
            }
            return scene.cameraRay((float)((a + filmShiftX) / width), (float)((b + filmShiftY) / height),
                    optics, pupilU, pupilV);
        }
    }

    /**
     * Transient storage. Row zero is at the bottom. Arrays have room for
     * width*height pixels, with three interleaved floats for each colour
     * and normal, one for view depth in blocks (0 for sky). Fill rgb for
     * every pixel. Guides start at zero and support denoising and post.
     * Do not retain or access the arrays after render() returns.
     */
    record Tile(int x, int y, int width, int height, int pass, float[] rgb, float[] albedo,
                float[] normal, float[] depth) {
        public int size() { return width * height; }
        public int pixelX(int i) { return x + i % width; }
        public int pixelY(int i) { return y + i / width; }

        public void guides(int i, RayBatch.Vec3 color, RayBatch.Vec3 n, float z) {
            albedo[3*i] = color.x(); albedo[3*i+1] = color.y(); albedo[3*i+2] = color.z();
            normal[3*i] = n.x(); normal[3*i+1] = n.y(); normal[3*i+2] = n.z();
            depth[i] = z;
        }
    }

    /** Called serially on the queue worker. Pass and pixel indices start at zero. */
    @FunctionalInterface
    interface Session extends AutoCloseable {
        void render(Tile tile) throws IOException;
        @Override default void close() throws IOException {}
    }
}
