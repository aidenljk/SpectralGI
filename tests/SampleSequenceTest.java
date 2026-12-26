import dev.spectralgi.api.SampleSequence;
import dev.spectralgi.api.SpectralIntegrator;

/** Cross-language sequence, pixel addressing and deterministic stream tests. */
public final class SampleSequenceTest {
    private static void check(boolean valid) {
        if (!valid) throw new AssertionError();
    }

    private static void invalid(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Accepted an invalid sample");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    public static void main(String[] args) {
        int seed = 0xa43e52f1;
        var frame = new SpectralIntegrator.Frame(256, 160, seed, 1.5f);
        int fingerprint = 0x811c9dc5;
        // Matches tests/native/detector.cpp, including the block rollover.
        for (int i = 0; i <= 65536; i++) {
            var point = frame.samples(83, 129, i);
            for (int d = 0; d < SampleSequence.DIMENSIONS; d++) {
                float v = point.value(d);
                check(v >= 0 && v < 1);
                fingerprint = (fingerprint ^ (int)(v * 16777216)) * 16777619;
            }
        }
        check(fingerprint == 0x23010802);

        var point = frame.samples(29, 67, 1234);
        var repeat = new SampleSequence(67 * 256 + 29, seed, 1234);
        for (int i = 0; i < 12; i++) {
            int stream = point.seed(i);
            check(stream == repeat.seed(i) && stream != point.seed(i + 1));
            check(stream != frame.samples(29, 67, 1235).seed(i));
            check(stream != frame.samples(29, 68, 1234).seed(i));
            check(stream != new SampleSequence(67 * 256 + 29, seed + 1, 1234).seed(i));
            double a = SampleSequence.random(stream, 10);
            check(a >= 0 && a < 1 && a == SampleSequence.random(repeat.seed(i), 10));
            check(a != SampleSequence.random(stream, 11));
        }
        invalid(() -> point.value(-1));
        invalid(() -> point.value(SampleSequence.DIMENSIONS));
        invalid(() -> frame.samples(0, 0, -1));
        invalid(() -> frame.samples(256, 0, 0));
        invalid(() -> frame.samples(0, 160, 0));
        invalid(() -> frame.samples(-1, 1, 0));
        System.out.println("PASS sample sequence, native parity and independent streams");
    }
}
