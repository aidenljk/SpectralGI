package dev.spectralgi;

import dev.spectralgi.api.Shutter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Output policy is independent of transport and of the frame numbers used by the sampler. */
record CinemaPlan(int first, int end, boolean exr, boolean png, boolean aov, boolean resume,
                  Path pose, Path focus, Path weather, Shutter shutter, boolean interpolate) {
    CinemaPlan(int first, int end, boolean exr, boolean png, boolean aov, boolean resume,
               Path pose, Path focus, Path weather) {
        this(first,end,exr,png,aov,resume,pose,focus,weather,Shutter.INSTANT,false);
    }

    CinemaPlan {
        if (first < 0 || end <= first) throw new IllegalArgumentException("Expected 0 <= first frame < end frame");
        if (!exr && !png && !aov) throw new IllegalArgumentException("No cinema output selected");
    }

    static CinemaPlan defaults(OfflineSettings settings) {
        return take(settings, new java.util.HashMap<>());
    }

    static CinemaPlan take(OfflineSettings settings, Map<String, String> options) {
        int first = Integer.parseInt(Headless.take(options, "first-frame", System.getProperty("spectralgi.cinemaFirst", "0")));
        int end = Integer.parseInt(Headless.take(options, "end-frame", System.getProperty("spectralgi.cinemaEnd", "2147483647")));
        boolean resume = options.containsKey("resume") ? Headless.toggle(options, "resume")
                : Boolean.getBoolean("spectralgi.cinemaResume");
        boolean aov = options.containsKey("aov") ? Headless.toggle(options, "aov")
                : Boolean.getBoolean("spectralgi.cinemaAov");
        Path pose = override(Headless.take(options, "track", System.getProperty("spectralgi.cinemaTrack")));
        Path focus = override(options.remove("focus-track"));
        Path weather = override(options.remove("weather-track"));
        String fallback = !settings.exr && settings.png ? "png" : "full";
        String mode = Headless.take(options, "output", System.getProperty("spectralgi.cinemaOutput",fallback));
        String count = Headless.take(options, "time-samples", System.getProperty("spectralgi.cinemaTimeSamples"));
        String degrees = Headless.take(options, "shutter-angle", System.getProperty("spectralgi.cinemaShutter"));
        Shutter shutter = settings.shutter;
        boolean interpolate = settings.interpolate;
        if (degrees != null || count != null) {
            double angle = degrees != null ? Double.parseDouble(degrees) : Integer.parseInt(count) > 1 ? 180 : 0;
            shutter = new Shutter(angle, count == null ? (angle == 0 ? 1 : 9) : Integer.parseInt(count));
            interpolate = shutter.active();
        }
        if (options.containsKey("interpolate")) interpolate = Headless.toggle(options, "interpolate");
        else if (System.getProperty("spectralgi.cinemaInterpolate") != null)
            interpolate = Boolean.getBoolean("spectralgi.cinemaInterpolate");
        boolean exr = false, png = false;
        switch (mode) {
            case "full" -> { exr = true; png = settings.png; }
            case "png" -> png = true;
            case "exr" -> exr = true;
            case "aov" -> aov = true;
            default -> throw new IllegalArgumentException("Expected --output full, png, exr or aov");
        }
        if (options.containsKey("color-exr")) {
            boolean enabled=Headless.toggle(options,"color-exr");
            if (enabled && !exr) throw new IllegalArgumentException("--color-exr on needs --output full or exr");
            settings.cinemaColorExr=enabled;
        }
        return new CinemaPlan(first,end,exr,png,aov,resume,pose,focus,weather,shutter,interpolate);
    }

    private static Path override(String value) {
        if (value == null) return null;
        Path path = Path.of(value);
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException("Missing track " + path);
        return path;
    }

    Path file(Path source, String name) {
        Path track = switch (name) {
            case "track.txt" -> pose;
            case "focus.txt" -> focus;
            case "weather.txt" -> weather;
            default -> null;
        };
        return track != null ? track : source.resolve(name);
    }

    void configure(OfflineSettings settings) {
        settings.png = png;
        settings.exr = exr;
        settings.shutter = shutter;
        settings.interpolate = interpolate;
        if (!exr && !png) settings.denoiser = OfflineSettings.Denoiser.NONE;
    }

    int limit(int frames) {
        if (first >= frames) throw new IllegalArgumentException("First frame outside " + frames + " frame shot");
        return Math.min(end, frames);
    }
}
