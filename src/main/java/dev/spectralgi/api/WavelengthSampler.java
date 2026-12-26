package dev.spectralgi.api;

/**
 * Four correlated, continuously jittered wavelengths. The immutable table
 * includes any scene-specific wavelength importance hint. Each integration
 * weight already includes the 1/4 packet average. It is not a marginal PDF.
 */
public final class WavelengthSampler {
    public static final int LANES = 4;
    private final float[] rules;

    WavelengthSampler(float[] rules) {
        if (rules.length != 16 * 512) throw new IllegalArgumentException("Wavelength table length");
        this.rules = rules;
    }

    /**
     * Sample the centre of the wavelength ticket selected by a Sobol point.
     * The 24-bit value alone would always select an edge of the interval.
     * The half ticket must be added in double precision, including near 1.
     */
    public void sample(SampleSequence point, float[] nm, float[] weight) {
        sample(point.value(SampleSequence.WAVELENGTH) + 0x1.0p-25, nm, weight);
    }

    /**
     * Sample from one uniform double in [0,1). Sum radiance * observer *
     * weight over all four lanes. The arrays must be distinct. No native
     * calls or allocations occur here, and the sampler may outlive its scene.
     */
    public void sample(double u, float[] nm, float[] weight) {
        if (!(u >= 0 && u < 1) || nm == weight || nm.length < LANES || weight.length < LANES)
            throw new IllegalArgumentException("Expected one uniform variate and two four-lane arrays");
        double bits = u * 0x1.0p24;
        int rotation = (int)bits >>> 22;
        int slot = ((int)bits >>> 13) & 511;
        double coin = bits - ((int)bits & ~8191);
        int base = 16 * slot;
        boolean low = coin < rules[base];
        int rule = low ? base : 16 * (int)rules[base+1];
        double rank = coin + rules[base + (low ? 2 : 3)];
        double t = Math.min(1, rank * rules[rule+4]);
        for (int i = 0; i < LANES; i++) {
            int k = (i + rotation) & 3;
            float signed = rules[rule+8+k];
            float lo = Math.abs(signed);
            nm[i] = Math.min(Math.nextDown(lo + 1), (float)(lo + (signed > 0 ? t : 1-t)));
            weight[i] = rules[rule+12+k];
        }
    }
}
