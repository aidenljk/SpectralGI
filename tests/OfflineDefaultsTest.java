package dev.spectralgi;

import dev.spectralgi.api.Shutter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import static dev.spectralgi.OfflineSettings.Denoiser.*;

/** Run in an empty scratch directory. Refuse to touch any existing config. */
public final class OfflineDefaultsTest {
    static void check(boolean result) { if (!result) throw new AssertionError("offline defaults"); }

    public static void main(String[] args) throws Exception {
        var config = Files.createDirectory(Path.of("config"));
        var file = config.resolve("spectralgi-offline.properties");
        check(Settings.offlineDefaults().denoiser == OIDN && Settings.movieDefaults().denoiser == OPTIX_TEMPORAL);
        Files.writeString(file,"denoiser=NONE\n");
        check(Settings.movieDefaults().denoiser == NONE);
        Files.writeString(file,"denoiser=OIDN\nexr=false\npng=false\n");
        check(Settings.movieDefaults().denoiser == OPTIX_TEMPORAL);
        var old = CinemaPlan.defaults(Settings.movieDefaults());
        check(old.exr() && !old.png());
        var defaults = Settings.offlineDefaults();
        defaults.movieDenoiser = OIDN;
        defaults.denoiser = NONE;
        defaults.exr = false;
        defaults.png = true;
        defaults.shutter = new Shutter(180,17);
        defaults.interpolate = true;
        Settings.saveOfflineDefaults(defaults);
        var movie = Settings.movieDefaults();
        check(movie.denoiser == OIDN && Settings.offlineDefaults().denoiser == NONE);
        check(movie.shutter.equals(defaults.shutter) && movie.interpolate);
        var plan = CinemaPlan.defaults(movie);
        check(!plan.exr() && plan.png());
        Properties p = movie.save();
        check("OIDN".equals(p.getProperty("denoiser")) && !p.containsKey("movieDenoiser"));
        check(OfflineSettings.load(p).denoiser == OIDN);
        check(movie.adaptiveCanopy && movie.adaptiveWater);
        movie.adaptiveCanopy = false;
        var edited = OfflineSettings.load(movie.save());
        check(!edited.adaptiveCanopy && edited.adaptiveWater);
        System.out.println("PASS legacy defaults, independent cinema denoising, shutter and output");
    }
}
