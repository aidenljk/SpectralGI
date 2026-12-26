package dev.spectralgi;

import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.HeightFog;
import dev.spectralgi.api.SnowCoating;
import dev.spectralgi.api.PrecipitationField;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

/** Exercise all presence masks, record order and the per-frame origin. */
public final class FogVolumeTest {
    static final FogVolume BANK = new FogVolume(1, 4, 2, 7, 3, 5, .38f);
    static final HeightFog LAYER = new HeightFog(.045f, 63, 4, .6f);
    static final PrecipitationField GRID = new PrecipitationField(2, 6, 7, 4, new byte[PrecipitationField.SIZE]);
    static final GraphicsProgram PACK = GraphicsProgram.compile("spectralgi 1\npost=value*.5\ncloud=value");

    static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    static void reject(Runnable r) {
        try { r.run(); }
        catch (RuntimeException expected) { return; }
        throw new AssertionError("Accepted invalid volume");
    }

    static void masks() {
        var e = Environment.from(PACK.apply(new float[32])).whitecaps(1);
        float[] saved = e.snapshot();
        // Traverse forward and backward so growth and shrinkage both
        // have to move the packed program and preserve existing fields.
        for (int n = 0; n < 128; n++) {
            int flags = n < 64 ? n : 127 - n;
            var air = (flags & 16) == 0 ? BubbleField.NONE : new BubbleField(.7f, 1, List.of(BANK, BANK));
            var volumes = (flags & 4) == 0 ? List.<FogVolume>of() : List.of(BANK);
            var layer = (flags & 2) == 0 ? null : LAYER;
            var grid = (flags & 1) == 0 ? null : GRID;
            var snow = (flags & 8) == 0 ? null : new SnowCoating(.65f, 100);
            float moon = (flags & 32) == 0 ? Environment.LEGACY_MOON_DIAMETER : 1.25f;
            e.bubbles(air).fogVolumes(volumes).moonDiameter(moon).snowCoating(snow).precipitationField(grid).heightFog(layer);
            float[] camera = e.snapshot();
            check(camera[129] == flags + 1, "version " + flags);
            var r = Environment.from(camera);
            check(r.moonDiameter() == moon, "lunar diameter survival");
            check(java.util.Objects.equals(r.snowCoating(), snow), "coating survival");
            if (Boolean.getBoolean("native")) {
                float[] rgb = {1, 2, 3};
                NativeBridge.programPost(camera, rgb, 1, 1);
                check(Arrays.equals(rgb, new float[]{.5f, 1, 1.5f}), "native alignment " + flags);
            }
            check(r.fogVolumes().equals(volumes), "volume survival");
            check(r.bubbles().equals(air), "bubble survival");
            check(java.util.Objects.equals(r.heightFog(), layer), "height survival");
            check((r.precipitationField() == null) == (grid == null), "grid survival");
            check(Arrays.equals(PACK.apply(camera), camera), "embedded program");
            check(Arrays.equals(camera, GraphicsProgram.embedded(camera).apply(camera)), "packed round trip");
        }
        check(Arrays.equals(saved, e.snapshot()), "remove all fields");
        var full = Collections.nCopies(FogVolume.LIMIT, BANK);
        e.fogVolumes(full).heightFog(LAYER).precipitationField(GRID);
        check(e.fogVolumes().equals(full), "maximum list");
        reject(() -> e.fogVolumes(Collections.nCopies(FogVolume.LIMIT + 1, BANK)));
        e.translateEvents(8192, -4096);
        check(e.fogVolumes().getLast().x() == 8193 && e.fogVolumes().getFirst().z() == -4094, "floating origin");
        check(e.precipitationField().x() == 8194 && e.heightFog().equals(LAYER), "other weather fields");
    }

    static void malformed(boolean nativeCheck) {
        float[] a = Environment.from(PACK.apply(new float[32])).fogVolumes(List.of(BANK)).snapshot();
        for (float[] pair : new float[][]{{129, 1}, {129, 5.5f}, {129, 9}, {130, 32}, {130, 38},
                {130, 40}, {130, Float.POSITIVE_INFINITY}, {160, Float.NaN}, {161, -2e6f}, {162, -2e8f},
                {163, 0}, {164, .001f}, {165, 5000}, {166, -.1f}, {166, 11}}) {
            var c = a.clone();
            c[(int)pair[0]] = pair[1];
            reject(() -> Environment.from(c));
            if (nativeCheck) reject(() -> NativeBridge.programPost(c, new float[3], 1, 1));
        }
        if (nativeCheck) {
            float[] rgb = {1, 2, 3};
            NativeBridge.programPost(a, rgb, 1, 1);
            check(Arrays.equals(rgb, new float[]{.5f, 1, 1.5f}), "unaligned pack following local weather");
        }
    }

    static void origin() throws Exception {
        String text = "26000001.125,67,-27000001.625,4,1,5,.02|1,2,3,4,5,6,0";
        var opts = new HashMap<String, String>();
        opts.put("fog-volumes", text);
        opts.put("bubbles", "0.7,2");
        opts.put("bubble-volumes", text);
        var edit = SceneEdits.cameraOverride(opts);
        for (int shift : new int[]{0, -128, 256}) {
            float[] camera = edit.apply(new float[32], 26_000_000 + shift, -27_000_000 + shift);
            var env = Environment.from(camera);
            check(env.bubbles().equals(new BubbleField(.7f, 2, env.fogVolumes())), "bubble override");
            var v = env.fogVolumes().getFirst();
            var gains = new HashMap<String, String>();
            gains.put("bubbles", "off");
            float[] still = SceneEdits.cameraOverride(gains).apply(camera, 0, 0);
            check(Environment.from(still).bubbles().volumes().equals(env.fogVolumes()), "independent sources");
            gains.put("bubble-volumes", "off");
            float[] quiet = SceneEdits.cameraOverride(gains).apply(still, 0, 0);
            check(!Environment.from(quiet).bubbles().active(), "clear clouds");
            check(v.x() + shift == 1.125f && v.z() + shift == -1.625f, "subtract double origin first");
        }
        check(BubbleField.parse("2").equals(new BubbleField(2, 2)), "single strength");
        for (String invalid : new String[]{"NaN", "4.1", "-.01", "1,", ",2", "1,2,3"})
            reject(() -> BubbleField.parse(invalid));
        check(opts.isEmpty() && FogVolume.parse("off", 0, 0).isEmpty(), "option consumed");
        for (String invalid : new String[]{"1,2,3", text + "|", "0,1,2,3,4,5,NaN", "0,1,2,3,4,-1,1"})
            reject(() -> FogVolume.parse(invalid, 0, 0));
    }

    public static void main(String[] args) throws Exception {
        boolean nativeCheck = Boolean.getBoolean("native");
        if (nativeCheck) NativeBridge.load();
        masks();
        origin();
        malformed(nativeCheck);
        System.out.println("PASS local fog records, pack alignment and origin changes");
    }
}
