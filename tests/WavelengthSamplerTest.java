package dev.spectralgi.api;

/** Check both alias destinations, all rotations and the Sobol block rollover without a GPU. */
public final class WavelengthSamplerTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Wavelength ticket mismatch");
    }

    public static void main(String[] args) {
        // Paired slots exchange their upper halves. Each rule has 8192 tickets.
        // In [360, 368) the ticket centres are exactly representable as floats.
        var rules = new float[512 * 16];
        for (int slot = 0; slot < 512; slot++) {
            int base = slot * 16;
            rules[base] = 4096;
            rules[base + 1] = slot ^ 1;
            rules[base + 2] = 4096;
            rules[base + 3] = -4096;
            rules[base + 4] = 1f / 8192;
            for (int i = 0; i < 4; i++) {
                int bin = 360 + 4 * (slot & 1) + i;
                rules[base + 8 + i] = (i & 1) == 0 ? bin : -bin;
                rules[base + 12 + i] = i + 1;
            }
        }
        var sampler = new WavelengthSampler(rules);
        float[] nm = new float[4], weights = new float[4];
        int seen = 0;
        for (int pass = 0; pass <= 65536; pass++) {
            var point = new SampleSequence(42, 147, pass);
            int ticket = (int)(point.value(SampleSequence.WAVELENGTH) * 0x1p24f);
            int rotation = ticket >>> 22;
            int half = ticket >>> 12 & 1;
            int parity = (ticket >>> 13 ^ half) & 1;
            double t = ((ticket & 8191) ^ 4096) + .5;
            seen |= 1 << (rotation * 2 + half);
            sampler.sample(point, nm, weights);
            for (int i = 0; i < 4; i++) {
                int lane = (i + rotation) & 3;
                double offset = (lane & 1) == 0 ? t / 8192 : 1 - t / 8192;
                check(nm[i] == 360 + 4 * parity + lane + offset && weights[i] == lane + 1);
            }
        }
        check(seen == 255);
        // A user-supplied double already contains its own sub-ticket coordinate.
        sampler.sample(0, nm, weights);
        check(nm[0] == 360.5 && nm[1] == 361.5);
        sampler.sample(.25 * 0x1.0p-24, nm, weights);
        check(nm[0] == Math.nextUp(360.5f) && nm[1] == Math.nextDown(361.5f));
        System.out.println("PASS wavelength ticket centres, rotations and continuous input");
    }
}
