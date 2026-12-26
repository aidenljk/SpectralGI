package dev.spectralgi;

import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.WeatherTrack;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** A fixed camera at the daily clock wrap. No world or GPU needed. */
public final class WeatherTrackTest {
    static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    static void near(double found, double expected) {
        if (!(Math.abs(found - expected) < .00001)) throw new AssertionError(found + " vs " + expected);
    }
    static void position(float[] camera, double x, double z, double time) {
        var env = Environment.from(camera);
        near(env.cloudDisplacementX(), x);
        near(env.cloudDisplacementZ(), z);
        near(camera[18], time);
    }
    static void skyTracks(float[] base) throws Exception {
        var start = Environment.from(base).stellarSky(true).night(1,0).heightFog(
                new dev.spectralgi.api.HeightFog(.01f,62,4,.6f)).snapshot();
        var night = WeatherTrack.parse("""
                # clock and wind, then the named groups
                channels night sun
                0 0 1 0 0 4 350 -60 0 .8
                2 4 0 1 8 0 370 -30 0 .2
                """,start);
        var midpoint = night.apply(1,start);
        near(midpoint[45],4); near(midpoint[44],2);
        near(midpoint[14],Math.sqrt(.5)); near(midpoint[15],-Math.sqrt(.5));
        near(midpoint[40],start[40]); near(midpoint[39],start[39]);
        check(Environment.hasStellarSky(Environment.from(midpoint).sky(true,2).snapshot()),"star switch lost");
        check(Environment.from(midpoint).heightFog().equals(Environment.from(start).heightFog()),"unkeyed fog");
        near(night.apply(50,start)[44],0);
        check(Arrays.equals(midpoint,night.apply(1,start)),"out of order sky keys");
        var full = WeatherTrack.parse("0 0 1 0 .1 0 0 0 1 179 40 1 0 .02 60 2 .2 .4 80 1 4 2 .5",start);
        var named = WeatherTrack.parse("channels snow night weather fog sun bubbles\n"
                + "0 0 1 0 .4 80 2 .5 .1 0 0 0 1 .02 60 2 .2 179 40 1 0 1 4",start);
        check(Arrays.equals(named.apply(0,start),full.apply(0,start)),"channel layout");
        var pulse=WeatherTrack.parse("channels night\n0 0 0 0 3 5",midpoint).apply(0,midpoint);
        near(pulse[45],3); near(pulse[44],5); near(pulse[15],midpoint[15]);
        var clouds=WeatherTrack.parse("channels weather\n0 0 0 0 1 .4 .5 .7 1",pulse).apply(0,pulse);
        near(clouds[44],5); near(clouds[45],3);
        var edits=new HashMap<>(Map.of("night","1.25,2","stellar-sky","on"));
        var withStars=SceneEdits.take(edits).view().apply(base,0,0);
        check(Arrays.equals(withStars,Environment.from(base).night(1.25f,2).stellarSky(true).snapshot())
                && edits.isEmpty(),"night override");
        for (String invalid : new String[]{"", "0", "1,1,1", "1,-1", "8.1,1", "NaN,0"}) {
            try { SceneEdits.take(new HashMap<>(Map.of("night",invalid))); throw new AssertionError(invalid); }
            catch (IllegalArgumentException expected) {}
        }
        for (String bad : new String[]{"channels", "channels sun", "channels wind\n0 0 0 0",
                "channels night night\n0 0 0 0 1 1 1 1", "0 0 0 0\nchannels weather",
                "channels night\n0 0 0 0 8.01 2", "channels night\n0 0 0 0 2 -1",
                "channels night\n0 0 0 0 1", "channels bubbles\n0 0 0 0 8 4",
                "channels sun\n0 0 0 0 12 -91 0 .1","channels night\n0 0 0 0 0 NaN"}) {
            try { WeatherTrack.parse(bad,start); throw new AssertionError(bad); }
            catch (IllegalArgumentException expected) { check(expected.getMessage().contains("line "), "no line"); }
        }
    }

    public static void main(String[] args) throws Exception {
        float[] start = new float[32];
        start[18] = 86398;
        var pack = GraphicsProgram.compile("spectralgi 1\npost=value*2");
        float[] base = pack.apply(Environment.from(start).clouds(true, .6f, 185, 64, .7f).convection(true)
                .weather(0, 0, .25f, .66f).cloudDisplacement(1234.25, -470.81).snapshot());
        float[] copy = base.clone();
        skyTracks(base);
        check(Arrays.equals(WeatherTrack.parse("# empty", start).apply(1, start),start),"inactive track");
        var shot = WeatherTrack.parse("""
                # shot, elapsed, X Z, cover, rain, storm, local, wet, az, elevation, sun, moon
                0 0 4 0 .2 0 0 0 0 350 30 1 0
                4 8 0 6 .8 1 .4 -1 1 370 60 .2 .5  # rotate through zero
                6 8 0 6 .8 1 .4 -1 1 370 60 .2 .5
                8 9 0 0 .6 .8 0 .7 .8 390 60 .2 .5
                """, base);
        check(shot.active() && shot.duration()==8, "duration");
        near(shot.elapsed(-.01),0);
        near(shot.elapsed(.998),1.996);
        near(shot.elapsed(1.002),2.004);
        near(shot.elapsed(4.71),8);
        near(shot.elapsed(6.02),8.01);
        near(shot.elapsed(12),9);
        try { shot.elapsed(Double.NaN); throw new AssertionError("invalid clock"); }
        catch (IllegalArgumentException expected) {}
        try { WeatherTrack.parse("",base).elapsed(1); throw new AssertionError("empty clock"); }
        catch (IllegalStateException expected) {}
        position(shot.apply(15,base),1250.25,-443.81,7);
        position(shot.apply(-1,base),1234.25,-470.81,86398);
        position(shot.apply(4,base),1250.25,-446.81,6);
        float[] mid = shot.apply(2,base);
        position(mid,1246.25,-464.81,2);
        near(mid[14], Math.sqrt(.5)); near(mid[15], Math.sqrt(.5)); near(mid[16], 0);
        near(mid[17], .6); near(mid[24], .25); near(mid[25], .5);
        near(mid[33], .2); near(mid[34], .25); near(mid[35], -.5); near(mid[39], .5);
        near(mid[36], Math.atan2(3,2)); near(mid[37], Math.sqrt(13)); near(mid[40], .5);
        near(mid[41], 185); near(mid[42], 64);
        check(Environment.from(mid).convection(), "convection lost");
        check(Arrays.equals(shot.apply(4,base),shot.apply(5.5,base)), "paused clock");
        check(Arrays.equals(mid,pack.apply(GraphicsProgram.EMPTY.apply(mid))), "pack lost");
        for (int i=0;i<=192;i++) shot.apply(i/24.,base);
        check(Arrays.equals(mid,shot.apply(2,base)) && Arrays.equals(copy,base), "seek changed the frame");
        String day = "0 0 0 0 .45 0 0 0 0 345 10 .7 0 ";
        var valley = WeatherTrack.parse(day + "0 60 2 .2\n4 2 0 1 .6 0 0 0 0 375 30 1 0 .04 68 6 .8",base);
        var bank = valley.apply(2,base);
        var medium = Environment.from(bank).heightFog();
        near(medium.extinction(),.02);
        near(medium.baseY(),64);
        near(medium.falloff(),4);
        near(medium.anisotropy(),.5);
        near(bank[15],Math.sin(Math.toRadians(20)));
        near(bank[16],0);
        check(Environment.from(valley.apply(0,bank)).heightFog()==null,"clear layer");
        check(Arrays.equals(bank,valley.apply(2,base)) && Arrays.equals(bank,pack.apply(GraphicsProgram.EMPTY.apply(bank))),
                "seek into fog");
        check(Environment.from(shot.apply(2,bank)).heightFog().equals(medium), "short track dropped fog");
        var winter = WeatherTrack.parse(day + "0 60 2 .2 0 80\n"
                + "2 4 0 1 .6 .8 0 -.7 0 365 45 1 0 .04 68 6 .8 .5 100\n"
                + "4 8 0 1 .6 .8 0 -.7 0 375 30 1 0 .02 68 6 .8 1.0 200", base);
        var powder = winter.apply(3,base);
        var coated = Environment.from(powder);
        near(coated.snowCoating().waterEquivalent(), .75);
        near(coated.snowCoating().radiusMicrons(), 150);
        near(coated.heightFog().extinction(), .03);
        near(Environment.from(winter.apply(1,base)).snowCoating().radiusMicrons(),100);
        check(Environment.from(winter.apply(0,powder)).snowCoating() == null, "bare key");
        check(Environment.from(valley.apply(3,powder)).snowCoating().equals(coated.snowCoating()), "unkeyed snow");
        check(Arrays.equals(powder,winter.apply(3,base)) && Arrays.equals(powder,pack.apply(powder)), "snow seek");
        var reservoir = WeatherTrack.parse(day + "0 60 2 .2 0 80 0 4\n"
                + "2 4 0 1 .6 .8 0 -.7 0 365 45 1 0 .04 68 6 .8 .5 100 2 0", base);
        var cloud = new FogVolume(4,61,7,1,.5f,1,.4f);
        var air = new BubbleField(1,1,java.util.List.of(cloud));
        var pool = Environment.from(base).bubbles(air).snapshot();
        var sampleAir = reservoir.apply(.5,pool);
        var top = Environment.from(sampleAir);
        near(top.bubbles().falls(),.5);
        near(top.bubbles().wake(),3);
        near(top.snowCoating().waterEquivalent(),.125);
        check(top.bubbles().volumes().equals(air.volumes()), "bubble key replaced authored list");
        check(Environment.from(winter.apply(.5,pool)).bubbles().equals(air), "short key dropped bubbles");
        check(Arrays.equals(sampleAir,pack.apply(sampleAir)), "bubble key dropped pack");
        check(Arrays.equals(sampleAir,reservoir.apply(.5,pool)), "bubble seek");
        for (var tail : new String[]{"0 60 2 .2 0 80 -1 0", "0 60 2 .2 0 80 0 4.5", "0 60 2 .2 0 80 0",
                "0 60 2 .2 0", "0 60 2 .2 -1 80", "0 60 2 .2 1.1 0", "-1 0 1 .5","0 0 0 0",".1 64 3 .99",".1 64 3","0 0 1 NaN"}) {
            try { WeatherTrack.parse(day + tail, base); throw new AssertionError(tail); }
            catch (IllegalArgumentException expected) {}
        }
        var shortTrack = WeatherTrack.parse("0 0 0 0\n2 400 -3 -4",start);
        var moved=shortTrack.apply(1,base);
        var initial = Environment.from(start);
        position(moved,initial.cloudDisplacementX()-150,initial.cloudDisplacementZ()-200,198);
        near(moved[39],.66); near(moved[40],.6);
        var snow = WeatherTrack.parse("0 0 0 0 .8 1 0 -1 .2",start).apply(0,start);
        near(snow[35],-1); near(snow[39],.2);
        for (String bad : new String[]{"0 0 0", "0 0 0 0 0", "1 0 0 0", "0 1 0 0", "0 0 22 22",
                "0 0 0 0\n1 1 0 0 .1 .1 .1 .1 .1", "0 0 0 0\n0 1 1 1", "0 0 0 0\n1 1 0 0\n2 0 0 0",
                "0 0 0 0 0 1 -1 0 0", "0 0 0 0 0 1 0 0 1 179 -96 1 0", "0 0 0 0\n1 NaN 0 0",
                "0 Infinity 2 1", "0 0 0 0\n1 5000000000 10 0"}) {
            try { WeatherTrack.parse(bad,base); throw new AssertionError("Accepted "+bad); }
            catch (IllegalArgumentException expected) { check(expected.getMessage().contains("line "), "no line"); }
        }
        var options = new HashMap<>(Map.of("convection","off", "subsurface",".37"));
        var changes = SceneEdits.take(options);
        var changed = changes.view().apply(base, 0, 0);
        check(options.isEmpty() && changes.requested() && !Environment.from(changed).convection(), "headless edit");
        near(changed[56], -.63);
        check(!SceneEdits.take(options).requested(), "empty edits");
        options.putAll(Map.of("sky", "3.5", "sun", "3,4,0,.7,.4", "moon-phase", "6",
                "rough-diffuse", "on", "rough-glass", "on", "natural-water", "on", "aerial", "on",
                "wet-surfaces", "on", "convection", "off", "other", "preserved"));
        var lit = SceneEdits.take(options);
        check(lit.requested() && options.equals(Map.of("other", "preserved")), "lighting options");
        var manual = Environment.from(base).sky(true, 3.5f).sun(3, 4, 0, .7f, .4f).moonPhase(6)
                .roughDiffuse(true).roughGlass(true).naturalWater(true).aerialPerspective(true)
                .wetSurfaces(true).convection(false).snapshot();
        check(Arrays.equals(manual, lit.view().apply(base, 0, 0)) && Arrays.equals(base, copy), "lighting override");
        options.clear();
        options.putAll(Map.of("sky", "off", "moon-phase", "-1", "aerial", "off"));
        var dark = SceneEdits.take(options);
        check(Arrays.equals(dark.view().apply(manual, 0, 0),
                Environment.from(manual).sky(false, 1).moonPhase(-1).aerialPerspective(false).snapshot()), "legacy sky");
        for (String sun : new String[]{"0,0,0,1,0", "NaN,2,3,1,0", "1,2,3,-1,.1", "1,2,3,4", "1,2,3,1,1.1"}) {
            try { SceneEdits.take(new HashMap<>(Map.of("sun", sun))); throw new AssertionError(sun); }
            catch (IllegalArgumentException expected) {}
        }
        for (var item : Map.of("subsurface","NaN","convection","true", "moon-phase", "8", "sky", ".9",
                "aerial", "1", "rough-glass", "false", "natural-water", "onon").entrySet()) {
            try { SceneEdits.take(new HashMap<>(Map.of(item.getKey(),item.getValue()))); throw new AssertionError(item); }
            catch (IllegalArgumentException expected) {}
        }
        var path = Files.createTempFile("weather", ".txt");
        var cameraKeys = Files.createTempFile("poses", ".txt");
        try {
            Files.writeString(path, "\ufeff" + shot.source());
            var scene = new SceneSnapshot();
            scene.camera = base;
            var sample = SceneEdits.take(new HashMap<>(Map.of("weather-track",path.toString(), "at","2")));
            check(sample.requested(), "weather override ignored");
            sample.apply(scene);
            check(Arrays.equals(scene.camera,mid), "headless frame disagrees with track");
            scene.camera = base;
            Files.writeString(cameraKeys, "curve linear\n0 112.25 65 158 -80 0 45 0\n4 114.25 69 160 -40 10 65 20\n");
            var pose = dev.spectralgi.api.CameraTrack.load(cameraKeys).at(2);
            scene.originX=112;
            scene.originZ=160;
            for (boolean rainy : new boolean[]{false,true}) {
                var opts = new HashMap<>(Map.of("track", cameraKeys.toString(), "at", "2"));
                if (rainy) opts.put("weather-track", path.toString());
                var edits = SceneEdits.take(opts);
                check(edits.requested() && opts.isEmpty(), "pose option ignored");
                scene.camera = base;
                edits.apply(scene);
                float[] expected = (rainy ? mid : base).clone();
                pose.apply(expected,112,160);
                check(Arrays.equals(expected,scene.camera) && Arrays.equals(copy,base), "pose replay");
                near(scene.camera[0],1.25); near(scene.camera[1],67); near(scene.camera[2],-1);
            }
            scene.camera = base;
            var ice = SceneEdits.take(new HashMap<>(Map.of("cloud-ice",".375","weather-track",path.toString(),"at","2")));
            ice.apply(scene);
            check(Arrays.equals(scene.camera, Environment.from(mid).cloudIce(.375f).snapshot()), "ice during weather track");
            var restored = SceneEdits.take(new HashMap<>(Map.of("cloud-radius","10")));
            restored.apply(scene);
            check(Arrays.equals(scene.camera,Environment.from(mid).cloudRadius(10).snapshot()), "liquid after ice");
            var rough = SceneEdits.take(new HashMap<>(Map.of("cloud-ice","0")));
            check(rough.requested(), "rough profile skipped");
            rough.apply(scene);
            check(Environment.from(scene.camera).cloudIce() == 0 && Arrays.equals(copy,base), "ice override mutated camera");
            for (var bad : java.util.List.of(Map.of("cloud-radius","10","cloud-ice",".5"),
                    Map.of("cloud-ice","-1"),Map.of("cloud-ice","NaN"),Map.of("cloud-ice","1.1"))) {
                try { SceneEdits.take(new HashMap<>(bad)); throw new AssertionError(bad); }
                catch (IllegalArgumentException expected) {}
            }
            for (String k : new String[]{"at", "weather-track", "track"}) {
                try { SceneEdits.take(new HashMap<>(Map.of(k,"0"))); throw new AssertionError("missing key"); }
                catch (IllegalArgumentException ok) {}
            }
            Files.writeString(path,"# Bad\n0 0 4 29");
            try { WeatherTrack.load(path,base); throw new AssertionError("read malformed weather"); }
            catch (java.io.IOException ok) { check(ok.getMessage().contains("line 2"), "missing location"); }
        } finally { Files.deleteIfExists(path); Files.deleteIfExists(cameraKeys); }
        System.out.println("PASS weather track, seek, holds, drift and headless overrides");
    }
}
