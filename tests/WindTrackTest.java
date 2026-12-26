import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.WindTrack;
import java.util.Arrays;

/** Integration, resets, pack preservation and sub-tick drift in a long-lived world. */
public final class WindTrackTest {
    static float[] camera(float time, float direction, float speed) {
        var c = new float[32];
        c[18] = time;
        return Environment.from(c).wind(direction, speed).snapshot();
    }

    static void check(float[] c, double x, double z) {
        var e = Environment.from(c);
        if (!(Math.abs(x - e.cloudDisplacementX()) < 2e-5 && Math.abs(z - e.cloudDisplacementZ()) < 2e-5))
            throw new AssertionError("expected " + x + "," + z + " got " +
                    e.cloudDisplacementX() + "," + e.cloudDisplacementZ());
    }

    static void rejects(Runnable r) {
        try { r.run(); }
        catch (IllegalArgumentException ok) { return; }
        throw new AssertionError("Invalid travel accepted");
    }

    public static void main(String[] args) {
        var track = new WindTrack();
        var east = camera(60, 0, 8);
        float quarter = (float)(Math.PI / 2);
        var south = camera(60, quarter, 8);
        var fast = camera(62, quarter, 12);
        var pack = GraphicsProgram.compile("spectralgi 1\nsky=0.5*value\npost=value+0.1");
        float[] input = pack.apply(east), copy = input.clone();
        float[] first = track.apply(60, input);
        check(first, 480, 0);
        if (!Arrays.equals(input, copy) || !Arrays.equals(first, pack.apply(GraphicsProgram.EMPTY.apply(first))))
            throw new AssertionError("mutated input or lost graphics program");
        check(track.apply(60, south), 480, 0);
        check(track.apply(62, fast), 480, 20);
        check(track.apply(63, east), 484, 26);
        check(track.apply(63, Environment.from(east).cloudTravel(17).snapshot()), 17, 0);
        check(track.apply(64, east), 25, 0);
        check(track.apply(65, Environment.from(east).cloudDisplacement(33, -11).snapshot()), 33, -11);
        check(track.apply(66, east), 41, -11);
        check(track.apply(1, camera(1, 0, 2)), 2, 0);
        track.reset();
        check(track.apply(120, east), 480, 0);

        // A wrapped frame clock must not reset accumulated drift or stall sub-tick motion.
        double start = 21_000_000.75;
        track.reset();
        check(track.apply(start, camera(86400, 0, 8)), 691200, 0);
        for (int i = 1; i <= 1000; i++) {
            double dt = i * .013;
            check(track.apply(start + dt, camera((float)dt, 0, 8)), 691200 + 8 * dt, 0);
        }
        check(track.apply(start + 13, camera(13, 0, 0)), 691304, 0);
        check(track.apply(start + 16, camera(16, 0, 0)), 691304, 0);

        double x = 176_998_900.75123, z = -9_149_234_737.89512;
        var vector = Environment.from(input).cloudDisplacement(x, z);
        check(vector.snapshot(), x, z);
        check(Environment.from(vector.snapshot()).cloudTravel(-90).snapshot(), -90, 0);
        check(track.apply(start + 17, vector.snapshot()), x, z);
        rejects(() -> track.apply(Double.NaN, east));
        rejects(() -> track.apply(start + 3e10, east));
        check(track.apply(start + 18, east), x + 8, z);
        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -1e10 - .5, 1e10 + .5}) {
            rejects(() -> vector.cloudDisplacement(bad, 0));
            rejects(() -> vector.cloudDisplacement(0, bad));
        }
        check(vector.snapshot(), x, z);
        track.reset();
        var shortFrame = new float[32];
        shortFrame[18] = 10;
        check(track.apply(10, shortFrame), 40 * Math.cos(.42f), 40 * Math.sin(.42f));
        System.out.println("PASS continuous wind");
    }
}
