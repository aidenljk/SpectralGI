package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.SnowCoating;
import java.util.Arrays;
import java.util.HashMap;

/** Clock integration, scene overrides and cross-language record validation. */
public final class SnowCoatingTest {
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void reject(Runnable job) {
        try { job.run(); }
        catch (RuntimeException expected) { return; }
        throw new AssertionError("Invalid snow record accepted");
    }

    static void history() {
        var clock = new SnowHistory();
        var stepped = new SnowHistory();
        check(!clock.active() && clock.coating() == null, "initial clock");
        for (float intensity : new float[]{1, .2f, 0, .95f, 0, 0, 0}) {
            clock.advance(60, intensity);
            for (int i = 0; i < 3600; ++i) stepped.advance(1. / 60, intensity);
            var old = clock.coating();
            check(old.equals(stepped.coating()), "frame-dependent storm " + old + " vs " + stepped.coating());
            clock.advance(0, 1);
            check(clock.coating().equals(old), "paused storm");
        }
        var settled = clock.coating();
        clock.advance(100, 0);
        var aged = clock.coating();
        check(aged.radiusMicrons() > settled.radiusMicrons() &&
                aged.waterEquivalent() < settled.waterEquivalent(), "aged grains");
        clock.advance(5, 1);
        check(clock.coating().radiusMicrons() < aged.radiusMicrons(), "fresh powder");
        clock.advance(10000, 0);
        check(!clock.active() && clock.coating() == null, "snow disappeared");
        clock.advance(10000, 1);
        check(clock.coating().waterEquivalent() == 1.45f, "deep storm");
        clock.clear();
        check(!clock.active(), "world change");
    }

    static void options() throws Exception {
        var opts = new HashMap<String, String>();
        opts.put("snow-coating", ".625,140");
        var edit = SceneEdits.cameraOverride(opts);
        check(opts.isEmpty(), "unconsumed override");
        var camera = edit.apply(new float[32], 3200, -2000);
        check(new SnowCoating(.625f, 140).equals(Environment.from(camera).snowCoating()), "CLI edit");
        opts.put("snow-coating", "off");
        var bare = SceneEdits.cameraOverride(opts).apply(camera, 0, 0);
        check(Environment.from(bare).snowCoating() == null, "CLI off");
        for (var bad : new String[]{"", "1", "0,20", "-1,80", "1,NaN", "9,120", "1,80,"})
            reject(() -> SnowCoating.parse(bad));
    }

    static void records(boolean nativeCheck) {
        var pack = GraphicsProgram.compile("spectralgi 1\nsnow=value\npost=value*.5");
        float[] base = pack.apply(Environment.from(new float[32]).whitecaps(.8f).snapshot());
        float[] c = Environment.from(base).snowCoating(new SnowCoating(8, 2000)).snapshot();
        check(c[129] == 9 && c.length == base.length + 2 && c[160] == 8 && c[161] == 2000, "layout");
        check(Arrays.equals(base, Environment.from(c).snowCoating(null).snapshot()), "detach");
        for (float[] field : new float[][]{{129, 17}, {129, 8}, {130, 33}, {130, 35},
                {160, 0}, {160, 8.001f}, {160, Float.NaN}, {161, 39}, {161, 2001}, {161, Float.NaN}}) {
            float[] invalid = c.clone();
            invalid[(int)field[0]] = field[1];
            reject(() -> Environment.from(invalid));
            if (nativeCheck) reject(() -> NativeBridge.programPost(invalid, new float[3], 1, 1));
        }
        if (nativeCheck) {
            float[] rgb = {2, 4, 6};
            NativeBridge.programPost(c, rgb, 1, 1);
            check(Arrays.equals(rgb, new float[]{1, 2, 3}), "program after snow record");
        }
    }

    public static void main(String[] args) throws Exception {
        boolean nativeCheck = Boolean.getBoolean("native");
        if (nativeCheck) NativeBridge.load();
        history();
        options();
        records(nativeCheck);
        System.out.println("PASS surface snow history, camera override and record bounds");
    }
}
