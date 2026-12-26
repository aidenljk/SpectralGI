package dev.spectralgi;

import dev.spectralgi.api.Shutter;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** Analytical moving occluder, unequal work per stratum and signed radiance. */
public final class ShutterFilmTest {
    static void near(double actual, double expected) {
        if (Math.abs(actual-expected) > 1e-6 || !Double.isFinite(actual))
            throw new AssertionError(actual + " != " + expected);
    }
    static void check(boolean ok,String message) { if (!ok) throw new AssertionError(message); }
    static void rejects(double angle, int times) {
        try { new Shutter(angle,times); throw new AssertionError("invalid shutter"); }
        catch (IllegalArgumentException expected) { }
    }

    static CinemaOutput.Sample sample(float value, int n, float alpha) {
        var rgb = new float[]{value, -value, .5f};
        var image = new RenderQueue.Accumulation(rgb,rgb.clone(),rgb.clone(),new float[]{0,0,n,0},
                n,true,false,0,n*.5,0,null);
        FloatBuffer weather = alpha == 0 ? null :
                FloatBuffer.wrap(new float[]{-100,.25f*alpha,.5f*alpha,.75f*alpha,alpha}).position(1);
        return new CinemaOutput.Sample(image,weather,null,new float[]{n,0,0,.75f});
    }

    static void adaptiveStreams() {
        var s = OfflineSettings.cinema();
        s.adaptive = true;
        s.adaptiveMerging = false;
        s.strict = false; // Adaptive sets native strict regardless of the manual preset.
        int base = 0xfffffe;
        for (var shutter : new Shutter[]{Shutter.INSTANT, new Shutter(180,3), new Shutter(270,256)}) {
            var seen = new HashSet<Integer>();
            int n = shutter.samples();
            for (int f=0; f<50; ++f) for (int k=0; k<n; ++k) {
                int seed = CinemaTake.exposureSeed(s,shutter,base,f,k);
                check(seen.add(seed) && seed >= 0 && seed <= 0xffffff,"warm frame reused a stream");
                if (f == 0) check(seed == shutter.seed(base,k),"changed the first exposure");
                s.seed = seed;
                check(s.toNative(0)[17] == seed && s.toNative(0)[9] == 1,"native stream or strict mode");
            }
            check(CinemaTake.historyMode(s,shutter,true,23,0) == 1,"ordinary warm frame");
            check(CinemaTake.historyMode(s,shutter,true,24,0) == 2,"retain guides");
            check(CinemaTake.historyMode(s,shutter,false,24,0) == 0,"resume after gap");
            check(CinemaTake.exposureSeed(s,shutter,base,24,0) == ((base+24*n*0x9e3779)&0xffffff),
                    "absolute stream for a slice starting at frame 24");
            int f = (1<<24)/n, k = (1<<24)%n;
            check(CinemaTake.exposureSeed(s,shutter,base,f,k) == base &&
                    CinemaTake.historyMode(s,shutter,true,f,k) == 0,"clear training on stream wrap");
            s.devices = OfflineSettings.Devices.CPU;
            check(CinemaTake.exposureSeed(s,shutter,base,23,0) == shutter.seed(base,0),"unguided CPU stream");
            s.devices = OfflineSettings.Devices.BOTH;
            check(CinemaTake.exposureSeed(s,shutter,base,23,0) == shutter.exposureSeed(base,23,0),
                    "hybrid GPU training needs fresh streams");
            s.devices = OfflineSettings.Devices.GPU;
            for (int mode=1; mode<=6; ++mode) {
                s.adaptiveMerging = mode == 1;
                s.adaptiveForce = mode >= 2 && mode <= 5 ? mode : 0;
                s.provider = mode == 6 ? "extension" : "";
                check(CinemaTake.exposureSeed(s,shutter,base,23,n-1) == shutter.seed(base,n-1),
                        "changed a merging, forced or extension stream");
            }
            s.provider = "";
            s.adaptive = false;
            check(CinemaTake.exposureSeed(s,shutter,base,23,0) == shutter.seed(base,0),"manual stream");
            s.adaptive = true;
        }
    }

    public static void main(String[] args) {
        adaptiveStreams();
        rejects(-1,1); rejects(360.1,8); rejects(Double.NaN,9); rejects(0,2); rejects(180,0);
        rejects(180,1); rejects(1,257);
        var settings = OfflineSettings.cinema();
        check(CinemaPlan.defaults(settings).shutter().equals(Shutter.INSTANT), "default modified");
        var selected = CinemaPlan.take(settings,new HashMap<>(Map.of("time-samples","3")));
        check(selected.interpolate() && selected.shutter().equals(new Shutter(180,3)), "default angle");
        for(int times:new int[]{2,3,8,9,100,256}) {
            var aperture = new Shutter(360,times);
            double last = -1;
            var seeds = new HashSet<Integer>();
            for (int i=0;i<times;i++) {
                int seed = aperture.seed(Integer.MAX_VALUE,i);
                check((int)(float)seed == seed && seeds.add(seed), "rounded seed");
            }
            for(int f=0;f<5;f++) {
                double mean=0,duration=0;
                for(int i=0;i<times;i++) {
                    double t = aperture.seconds(f,5,24,i);
                    double start = aperture.boundary(f,5,24,i);
                    double end = aperture.boundary(f,5,24,i+1);
                    check(start<=t && t<=end, "out of stratum");
                    duration += end-start;
                    check(t>=last && t<=4./24, "rewind");
                    last=t; mean+=t/times;
                }
                if (f!=0 && f!=4) near(mean,f/24.);
                near(duration,(f==0 || f==4 ? .5 : 1)/24.);
            }
        }
        var film = new ShutterFilm(new Shutter(180,3));
        film.add(sample(8,23,1));
        film.add(sample(-2,3,0));
        try { film.finish(); throw new AssertionError("early publish"); }
        catch (IllegalStateException expected) { }
        film.add(sample(3,4,.25f));
        var shot = film.finish();
        var image = shot.image();
        near(image.beauty()[0],3);
        near(image.beauty()[1],-3);
        near(image.normal()[1],-3);
        near(image.albedo()[0],3);
        near(image.motion()[2],3);
        near(shot.specular()[0],10);
        near(image.samples(),30);
        near(image.seconds(),15);
        near(shot.weather().get(3),1.25/3.);
        float[] shown = WeatherLayer.blend(shot.weather(),image.beauty());
        near(shown[0],(.25-2+.25*.25+.75*3)/3.);
        near(shown[1],(.5+2+.25*.5-.75*3)/3.);
        near(shown[2],(.75+.5+.25*.75+.75*.5)/3.);
        var job = new RenderQueue.Job();
        job.frame(9,8,12);
        job.stratum(2,4);
        job.advance(.5,false);
        near(job.progress, .40625);
        System.out.println("PASS temporal aperture, stream seeds, unequal budgets, correlated weather, progress and signed film");
    }
}
