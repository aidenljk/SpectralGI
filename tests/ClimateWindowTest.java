package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.PrecipitationField;
import dev.spectralgi.api.WeatherTrack;
import static dev.spectralgi.api.PrecipitationField.*;
import java.util.Arrays;

/** Field layout, climate sampling cost, world alignment and weather key precedence. */
public final class ClimateWindowTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void invalid(Runnable r) {
        try {
            r.run();
            throw new AssertionError("Invalid field was accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void slidingWindow() {
        ClimateWindow window = new ClimateWindow();
        int[] calls = {0};
        ClimateWindow.Lookup source = (x,y,z) -> {
            calls[0]++;
            return z < 0 ? DRY : y >= 80 ? SNOW : RAIN;
        };
        var a = window.sample(1, -1, 79, 1, 0, 0, RAIN, source);
        check(a != null && calls[0] == SIZE && window.hasSnow());
        check(a.weight(SNOW, 0, 80, 2) == .5f && a.weight(RAIN, 0, 80, 2) == .5f);
        check(a.weight(DRY, 0, 80, 0) == .5f && a.weight(RAIN, 0, 80, 0) == .25f);
        check(window.sample(2, -8, 79, 7, 0, 0, RAIN, source) == a && calls[0] == SIZE);
        var b = window.sample(3, 0, 79, 1, 0, 0, RAIN, source);
        check(b != a && calls[0] == SIZE + 2*SIDE*SIDE);
        var c = window.sample(4, 0, 79, 1, 1024, -2048, RAIN, source);
        check(c != b && calls[0] == SIZE + 2*SIDE*SIDE);
        for (byte k = DRY; k <= SNOW; ++k)
            check(a.weight(k, 0, 81, -1) == c.weight(k, -1024, 81, 2047));
        check(window.sample(41, 0, 79, 1, 1024, -2048, RAIN, (x,y,z) -> RAIN) == null);
        check(!window.hasSnow());
        window.reset();
        check(!window.hasSnow());
        check(window.sample(42, 0, 79, 1, 1024, -2048, RAIN, source) != null);
    }

    public static void main(String[] args) {
        slidingWindow();
        byte[] cells = new byte[SIZE];
        for (int i = 0; i < SIZE; i++) cells[i] = (byte)(i%3);
        var field = new PrecipitationField(-3, 42, 7, 3, cells);
        Arrays.fill(cells, DRY);
        var pack = GraphicsProgram.compile("spectralgi 1\npost=value*2");
        var base = Environment.from(new float[32]).rain(1).weather(0,0,0,1)
                .precipitation(true,1).whitecaps(1).snapshot();
        check(!WeatherLayer.requested(base));
        float[] withPack = pack.apply(base);
        float[] frame = Environment.from(withPack).precipitationField(field).snapshot();
        check(WeatherLayer.requested(frame));
        check(Arrays.equals(frame,pack.apply(Environment.from(base).precipitationField(field).snapshot())));
        check(Arrays.equals(withPack,Environment.from(frame).precipitationField(null).snapshot()));
        var moved = Environment.from(frame).translateEvents(1024, -2048).precipitationField();
        check(moved.x() == 1021 && moved.y() == 42 && moved.z() == -2041 && moved.spacing() == 3);
        for (int j = 0; j < SIZE; j++) {
            int x = j%16, y = j/256, z = j/16%16;
            byte k = (byte)(j%3);
            check(moved.type(x,y,z) == k);
            check(moved.weight(k, moved.x()+x*3, moved.y()+y*3, moved.z()+z*3) == 1);
        }
        check(!Environment.hasPrecipitationField(WeatherTrack.parse(
                "0 0 1 0 .7 1 .4 -1 .5", frame).apply(0, frame)));
        check(Environment.hasPrecipitationField(WeatherTrack.parse("0 0 1 0", frame).apply(0, frame)));
        for (int index : new int[]{129,130,160,161,162,165,166,507}) {
            float[] bad = frame.clone();
            bad[index] = Float.NaN;
            invalid(() -> Environment.from(bad));
        }
        float[] bad = frame.clone();
        bad[166] = 3;
        invalid(() -> Environment.from(bad));
        bad[166] = 0;
        bad[507] = 256;
        invalid(() -> Environment.from(bad));
        invalid(() -> Environment.from(Arrays.copyOf(frame,507)));
        invalid(() -> new PrecipitationField(0,0,0,0,cells));
        cells[SIZE-1] = 3;
        invalid(() -> new PrecipitationField(0,0,0,1,cells));
        System.out.println("PASS climate record, world alignment, cache, pack and shot overrides");
    }
}
