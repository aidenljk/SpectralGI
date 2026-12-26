package dev.spectralgi;

import dev.spectralgi.api.Shutter;
import java.nio.FloatBuffer;
import java.util.ArrayList;

/** A single streaming exposure. Each temporal stratum estimates a different
 * image, so give them equal weight even when their path counts differ.
 * Memory for full-resolution planes is independent of the shutter count. */
final class ShutterFilm {
    private final Shutter shutter;
    private final ArrayList<StarGuide> stars = new ArrayList<>();
    private double[] radiance, precipitation;
    private float[] albedo, normal, motion, specular, water;
    private int count, samples, cpuPasses;
    private double seconds;
    private boolean cpu, gpu;

    ShutterFilm(Shutter shutter) { this.shutter = shutter; }

    void add(CinemaOutput.Sample sample) {
        if (count >= shutter.samples()) throw new IllegalStateException("Too many shutter samples");
        var image = sample.image();
        float[] rgb = image.beauty();
        if (count == 0) {
            radiance = new double[rgb.length];
            albedo = image.albedo();
            normal = image.normal();
            specular = sample.specular();
        } else {
            average(albedo, image.albedo(), count);
            average(normal, image.normal(), count);
            if (specular != null) average(specular, sample.specular(), count);
        }
        for (int i = 0; i < rgb.length; i++) radiance[i] += rgb[i];
        if (count == shutter.guide()) {
            motion = image.motion();
            water = sample.water();
        }
        if (sample.stars() != null) stars.add(sample.stars());
        if (sample.weather() != null) weather(sample.weather(), rgb);
        gpu |= image.gpu();
        cpu |= image.cpu();
        samples = Math.addExact(samples, image.samples());
        cpuPasses = Math.addExact(cpuPasses, image.cpuPasses());
        seconds += image.seconds();
        count++;
    }

    private static void average(float[] mean, float[] x, int n) {
        double step = 1./(n+1);
        for (int i = 0; i < mean.length; i++) mean[i] += ((double)x[i]-mean[i])*step;
    }

    private void weather(FloatBuffer layer, float[] rgb) {
        if (precipitation == null) precipitation = new double[layer.remaining()];
        // Integrate L - alpha*B at each instant. Averaging a foreground
        // independently of a moving background leaves bright silhouettes.
        int base = layer.position();
        for (int i = 0, p = 0; i < precipitation.length; i += 4, p += 3) {
            double alpha = layer.get(base+i+3);
            for (int k=0;k<3;k++) precipitation[i+k] += layer.get(base+i+k) - alpha*rgb[p+k];
            precipitation[i+3] += alpha;
        }
    }

    private FloatBuffer plate(float[] rgb) {
        if (precipitation == null) return null;
        float[] layer = new float[precipitation.length];
        for (int i = 0, p = 0; i < layer.length; i += 4, p += 3) {
            float alpha = layer[i+3] = (float)(precipitation[i+3]/count);
            for (int k=0;k<3;k++)
                layer[i+k] = (float)(precipitation[i+k]/count + (double)alpha*rgb[p+k]);
        }
        return FloatBuffer.wrap(layer);
    }

    CinemaOutput.Sample finish() {
        if (count != shutter.samples()) throw new IllegalStateException("Incomplete shutter exposure");
        float[] image = new float[radiance.length];
        for (int i = 0; i < image.length; i++) image[i] = (float)(radiance[i]/count);
        // Spatial error of a single stratum is not an error estimate for the exposure.
        var exposure = new RenderQueue.Accumulation(image,albedo,normal,motion,samples,gpu,cpu,cpuPasses,seconds,-1,null);
        return new CinemaOutput.Sample(exposure,plate(image),StarGuide.average(stars,count),specular,water);
    }
}
