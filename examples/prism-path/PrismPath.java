package example;

import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Result;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.SampleSequence;
import dev.spectralgi.api.SpectralIntegrator;
import dev.spectralgi.api.WavelengthSampler;
import java.util.Arrays;

import static dev.spectralgi.api.RayBatch.*;

/**
 * A small independent radiance integrator. Four balanced wavelengths share
 * a pixel sample. Each follows its own refracted direction. The extension
 * controls wavelength selection, MIS, path survival and accumulation.
 */
public final class PrismPath implements SpectralIntegrator {
    @Override public String id() { return "prism_path:pt"; }
    @Override public String revision() { return "7"; }
    @Override public boolean supportsLens() { return true; }
    @Override public Session open(RayScene scene, Frame frame) { return new Walk(scene, frame); }

    private static final class Walk implements Session {
        private static final int LANES = 4;
        private static final int N = RayBatch.MAX_RAYS;
        private final RayScene scene;
        private final Frame frame;
        private final Vec3 forward;
        private final WavelengthSampler sampler;
        private final float[] nm = new float[LANES], weights = new float[LANES];
        private final float[] integration = new float[N], glassWeight = new float[N / 2];
        private RayBatch current = new RayBatch(N), next = new RayBatch(N);
        private final RayBatch through = new RayBatch(N / 2);
        private final int[] pixel = new int[N], glassPixel = new int[N / 2];
        // Carry the roulette stream with the path, even if rays are
        // compacted, transmitted or processed in a different batch.
        private final int[] roulette = new int[N], glassRoulette = new int[N / 2];
        private final double[] beta = new double[N], eta2 = new double[N];
        private final float[] previousPdf = new float[N], cosine = new float[N / (2 * LANES)];

        Walk(RayScene scene, Frame frame) {
            this.scene = scene;
            this.frame = frame;
            sampler = scene.wavelengths();
            forward = scene.direction(.5f, .5f);
        }

        // A camera or delta event has no competing light sample.
        private static double power(double sampled, double other) {
            if (sampled <= 0 || other <= 0) return 1;
            return sampled*sampled / (sampled*sampled + other*other);
        }

        private double local(Result hit, float pdf) {
            double le = hit.radiance() * power(pdf, hit.lightHitPdf());
            le += hit.keyRadiance() * power(pdf, hit.keyHitPdf());
            double p = hit.lightPdf();
            if (p > 0) {
                double direct = (double)hit.incident() * hit.directScatter();
                le += direct * power(p, hit.directScatterPdf()) / p;
            }
            return le;
        }

        @Override public void render(Tile tile) {
            Arrays.fill(tile.rgb(), 0, 3*tile.size(), 0);
            for (int start = 0; start < tile.size(); start += N / (2 * LANES)) {
                int count = Math.min(tile.size()-start, N / (2 * LANES));
                current.clear();
                for (int i = 0; i < count; i++) {
                    int k = start+i;
                    int x = tile.pixelX(k), y = tile.pixelY(k);
                    var point = frame.samples(x, y, tile.pass());
                    var ray = frame.ray(scene, x, y, point);
                    cosine[i] = forward.dot(ray.direction());
                    sampler.sample(point, nm, weights);
                    for (int lane = 0; lane < LANES; lane++) {
                        int row = scene.primary(current, ray, nm[lane], point.seed(lane), DIRECT | SOLAR | REFLECT);
                        roulette[row] = point.seed(LANES + lane);
                        integration[row] = weights[lane];
                        pixel[row] = k;
                        beta[row] = eta2[row] = 1;
                        previousPdf[row] = 0;
                    }
                }
                for (int depth = 0; current.size() > 0; depth++) bounce(tile, start, depth);
            }
        }

        private void bounce(Tile tile, int start, int depth) {
            scene.trace(current);
            next.clear();
            through.clear();
            for (int row = 0; row < current.size(); row++) {
                Result h = current.get(row);
                int k = pixel[row];
                if (depth == 0 && row % LANES == 0) {
                    tile.guides(k, h.albedo(), h.shadingNormal(), h.distance()*cosine[k-start]);
                    add(tile.rgb(), k, h.foreground(), 1);
                }
                // A rare Fresnel reflection can see the entire solar disc.
                // Split only at the primary interface. Replaying uses the
                // same free-flight samples as the forced reflection.
                if (depth == 0 && h.event() == Event.BOUNDARY && h.delta() && h.fresnel() < 1) {
                    int copy = through.branch(h, TRANSMIT);
                    glassPixel[copy] = k;
                    glassRoulette[copy] = ~roulette[row];
                    glassWeight[copy] = integration[row];
                }
                double throughput = beta[row] * h.segment();
                // The four weights already contain the packet average.
                // Keep negative sensor components until the film is complete.
                double radiance = throughput * local(h, previousPdf[row]);
                if (depth == 0) radiance += h.aerialRadiance();
                add(tile.rgb(), k, h.observer(), integration[row]*radiance);
                throughput *= h.weight();
                if (!(throughput > 0)) continue;
                double scale = eta2[row];
                if ((h.delta() || h.roughBoundary()) && !h.reflected()) scale *= h.eta()*h.eta();
                if (depth >= 3) {
                    // Remove the radiance-mode index factor only for choosing
                    // the survival probability. Never clamp the estimator.
                    // A very well targeted sun direction can have a tiny
                    // throughput precisely because its density is large.
                    double estimate = throughput / scale;
                    if (h.ordinaryPdf() > 0) estimate *= Math.max(1, h.pdf()/h.ordinaryPdf());
                    double p = Math.clamp(estimate, .05, .95);
                    if (SampleSequence.random(roulette[row], depth) >= p) continue;
                    throughput /= p;
                }
                // Destination <= row. In-place path metadata compaction is safe.
                int dst = next.follow(h, DIRECT | SOLAR);
                integration[dst] = integration[row];
                roulette[dst] = roulette[row];
                beta[dst] = throughput;
                eta2[dst] = scale;
                previousPdf[dst] = h.delta() ? 0 : h.pdf();
                pixel[dst] = k;
            }
            if (through.size() != 0) {
                scene.trace(through);
                for (int i = 0; i < through.size(); i++) {
                    Result h = through.get(i);
                    if (!(h.weight() > 0)) continue;
                    int dst = next.follow(h, DIRECT | SOLAR);
                    integration[dst] = glassWeight[i];
                    roulette[dst] = glassRoulette[i];
                    beta[dst] = (double)h.segment() * h.weight();
                    eta2[dst] = h.eta()*h.eta();
                    previousPdf[dst] = 0;
                    pixel[dst] = glassPixel[i];
                }
            }
            RayBatch tmp = current;
            current = next;
            next = tmp;
        }

        private static void add(float[] rgb, int pixel, Vec3 v, double weight) {
            rgb[pixel*3] += (float)(weight*v.x());
            rgb[pixel*3+1] += (float)(weight*v.y());
            rgb[pixel*3+2] += (float)(weight*v.z());
        }
    }
}
