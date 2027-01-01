package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.Lens;
import dev.spectralgi.api.PackFile;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Run a captured scene without starting Minecraft. No client classes on this path. */
public final class Headless {
    private static final String USAGE = """
        java --enable-native-access=ALL-UNNAMED -cp <mod.jar> dev.spectralgi.Headless
          pack <first.sgi> [<next.sgi> ...] [--write <new.sgi>]
              Check and compose local graphics programs without loading a scene or renderer.
          warmup [--transport spectral|rgb] [--pack <pack.sgi|none>] [--dispersion on|off]
              Prepare and exercise the live OptiX programs without a scene. Defaults to spectral with dispersion.
          inspect <scene.sgscene> [--camera-medium probe]
          rgb <image.exr> <new.exr|new.pfm|new.npy>
          develop <image.exr|frame.aov> <new.png> [--view <scene.sgscene|frame.aov>] [--exposure multiplier]
              [--display classic|perceptual] [--look on|off] [--pack <post.sgi|none>] [--weather <weather.exr>]
              [--denoiser none|oidn] [--albedo <image.exr> --normal <image.exr>] [--normal-space world|view]
              Reads SpectralGI float EXRs. AOVs supply the camera, exposure and denoising guides.
              With an EXR, --view restores the captured settings. Defaults to unit exposure without a view.
          bake <scene.sgscene> <new.sgscene> [--pack <pack.sgi|none>] [--landscape fit|off]
          preview <scene.sgscene> <new.png> [--pack <pack.sgi|none>] [--size WxH] [--frames N] [--linear <new.exr>]
              [--dlss off|performance|balanced|quality|ultra-performance] [--transport rgb|spectral] [--fog distance|captured]
              [--look on|off|captured]
              [--sampling full|balanced|fast] [--bounces 1..12] [--dispersion on|off]
              [--warmup N] [--output png|timings|both] [--exposure auto|captured|multiplier]
              [--light-range blocks] [--tier-distance blocks] [--far-bounces N] [--coverage-band blocks]
              timings writes CSV instead of PNG. both adds a .csv sidecar to the PNG name.
              --linear saves reconstructed RGB before grading and visible precipitation.
          sequence <scene.sgscene> <new-directory> --weather-track <file> [--fps N] [--warmup N] [--passes N]
          sequence <recording-directory> <new-directory> [--track <file>] [--weather-track <file>]
              [--fps N] [--warmup N] [--passes N] [--first-frame N] [--end-frame N]
              [--interpolate on|off] Live preview settings apply except --frames and --linear.
              --output png (default), timings (timings.csv only) or both. Track files are kept.
          detail <scene.sgscene> <new-folder> --size WxH --crop left,top,width,height [--samples N]
              [--milestones 16,64,...] [--integrator path|branched] GPU only. Zero-based top-left coordinates.
              Photo camera, media, pack, transport and exposure options. Raw EXR, standard error and simple PNG.
          photo <scene.sgscene> <new-name> [--size WxH] [--samples N] [--device gpu|cpu|both]
              [--integrator adaptive|unbiased|path|branched|bdpt|vcm|ppm|sppm|mlt|namespace:name]
              [--denoiser oidn|none] [--seed N] [--look on|off] [--pack <pack.sgi|none>]
              [--focus blocks --f-stop N] [--sensor-width mm] [--blades N] [--blade-angle degrees] [--squeeze ratio]
              [--height-fog density,baseY,falloff,g] [--water-turbidity value] [--volumes on|off]
              [--dispersion on|off] [--water-dispersion on|off] [--filter-radius 0.5..2.5]
              Adaptive or unbiased only: [--adaptive-water on|off] [--adaptive-canopy on|off]
              Path and branched only: [--light-samples 1..16] [--manifold on|off]
              [--output full|png|exr] [--color-exr on|off] [--exposure captured|multiplier]
              [--keep-film on|off] [--resume-from <checkpoint.bin>]
              [--pause-file <path>]  Pause a resumable photo after a complete pass when this file exists.
          cinema <recording-directory> <new-name> [--fps N] [--denoiser temporal|oidn|none] [--pack <pack.sgi|none>]
              Same size, sample, device, integrator, look, seed, media, transport and lens options as photo.
              Uses base.sgscene with optional track.txt, focus.txt, weather.txt, frames.bin.gz and textures.bin.gz.
              [--track poses.txt] [--focus-track focus.txt] [--weather-track weather.txt]
              [--first-frame N] [--end-frame N] [--resume on|off] [--output full|png|exr|aov] [--aov on|off]
              [--color-exr on|off]   Extra nonnegative linear RGB sequence, off by default.
              [--shutter-angle 0..360] [--time-samples 1..256] [--interpolate on|off]
              An open shutter defaults to 9 times. --samples is the full budget per time.
              Ranges are zero-based, end exclusive. Resume checks an existing take before writing.
        A resumed photo uses --samples as the total budget and writes to a new directory.
        Preview and photo also accept --landscape fit|off. Omit to keep the recorded horizon.
        For a single capture, bake, preview and photo accept --track <file> or --weather-track <file>
        or both, with --at <shot-seconds>. Inspect prints the current pose as a camera key.
        For a scene file, bake, preview, sequence and photo accept --camera-medium probe|air|water|0xRRGGBBKK.
        Probe infers the surrounding material from geometry. Default keeps the recorded medium.
        Bake, preview, sequence, photo and cinema also accept --display classic|perceptual,
        --cloud-radius 0|6..14 (micrometres) or --cloud-ice 0..1 (smooth fraction)
        --sky turbidity|off (1..12), --sun x,y,z,daylight,moon (strengths 0..1), --moon-phase -1..7,
        --moon-diameter degrees (0.1..6.5, game 3.2, vanilla width 5.72, Earth 0.52),
        --night stars,aurora (strengths 0..8), --stellar-sky on|off,
        --aerial on|off, --rough-diffuse on|off, --rough-glass on|off, --natural-water on|off,
        --wet-surfaces on|off, --height-fog density,baseY,falloff,g|off, --convection on|off, --whitecaps 0..3
        and --subsurface 0..1 (weight of spatial scattering).
        --snow-coating mm,radius|off sets snow water equivalent in mm and optical radius in micrometres.
        --fog-volumes "worldX,y,worldZ,rx,ry,rz,density" sets a local cloud.
        --bubbles falls,wake sets underwater bubble strengths in [0,4]. One
        number sets both. Use off to disable both automatic sources.
        --bubble-volumes takes the same syntax as --fog-volumes for water.
        Join clouds with | inside the quotes or use off to remove them.
        Pack stages override the recorded stages. 'none' clears the pack.
        Photo writes spectralgi/renders/<new-name>/ in the working directory.
        """;

    private Headless() {}

    public static void main(String[] args) throws IOException {
        if (args.length == 0 || args[0].equals("--help")) {
            System.out.print(USAGE);
            return;
        }
        String mode = args[0];
        if (mode.equals("pack")) {
            pack(args);
            return;
        }
        int fixed = switch (mode) {
            case "warmup" -> 1;
            case "inspect" -> 2;
            default -> 3;
        };
        if (args.length < fixed || ((args.length - fixed) & 1) != 0)
            throw new IllegalArgumentException(USAGE);
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = fixed; i < args.length; i += 2) {
            if (!args[i].startsWith("--") || options.put(args[i].substring(2), args[i + 1]) != null)
                throw new IllegalArgumentException("Expected a unique option, got " + args[i]);
        }
        if (mode.equals("warmup")) {
            LivePreview.warmup(options);
            return;
        }
        Path source = Path.of(args[1]);
        if (mode.equals("cinema")) {
            cinema(source, args[2], options);
            return;
        }
        if (mode.equals("sequence") && Files.isDirectory(source)) {
            Path out = Path.of(args[2]).toAbsolutePath();
            if (Files.exists(out)) throw new IOException("Output already exists " + out);
            LivePreview.recording(source,out,options);
            System.out.println(out);
            return;
        }
        if (!Files.isRegularFile(source)) throw new IOException("Missing capture " + source);
        if (mode.equals("rgb")) {
            done(options);
            Path out = Path.of(args[2]).toAbsolutePath();
            if (Files.exists(out)) throw new IOException("Output already exists " + out);
            FilmImage.convertRgb(source, out);
            System.out.println(out);
            return;
        }
        if (mode.equals("develop")) {
            develop(source, Path.of(args[2]).toAbsolutePath(), options);
            return;
        }
        if (mode.equals("detail")) {
            FilmDetail.render(source, Path.of(args[2]).toAbsolutePath(), options);
            return;
        }
        if (mode.equals("photo")) {
            if (Boolean.getBoolean("spectralgi.serialStills")) {
                // The JVM can outlive an interrupted tools/stills.py process.
                // Keep this second lease until all output is closed.
                try (var file = FileChannel.open(Path.of("renderer.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                     var lock = file.tryLock(0, 1, false)) {
                    if (lock == null) throw new IOException("Another renderer is using this stills queue");
                    photo(source, args[2], options);
                }
            } else photo(source, args[2], options);
            return;
        }
        SceneSnapshot scene = SceneSnapshot.load(source);
        if (mode.equals("inspect")) {
            String check = options.remove("camera-medium");
            done(options);
            SceneEdits.inspect(scene, check);
            return;
        }
        Path out = Path.of(args[2]).toAbsolutePath();
        if (Files.exists(out)) throw new IOException("Output already exists " + out);
        String track = mode.equals("sequence") ? options.remove("weather-track") : null;
        if (mode.equals("sequence") && track == null)
            throw new IllegalArgumentException("sequence needs --weather-track <file>");
        SceneEdits edits = SceneEdits.take(options);
        edits.apply(scene);
        switch (mode) {
            case "bake" -> {
                done(options);
                if (!edits.requested())
                    throw new IllegalArgumentException("bake needs a scene, camera, display or pack edit");
                scene.save(out);
            }
            case "preview", "sequence" -> LivePreview.render(scene, out, options, track);
            default -> throw new IllegalArgumentException(USAGE);
        }
        System.out.println(out);
    }

    private static void pack(String[] args) throws IOException {
        var files = new ArrayList<Path>();
        Path target = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--write") && i == args.length - 2) target = Path.of(args[++i]);
            else if (args[i].startsWith("--")) throw new IllegalArgumentException(USAGE);
            else files.add(Path.of(args[i]));
        }
        String text = PackFile.join(files);
        var program = GraphicsProgram.compile(text);
        System.out.printf(Locale.ROOT, "Program %d/%d words, spectral walk required %b, post image required %b%n",
                program.wordCount(), GraphicsProgram.MAX_WORDS, program.requiresSpectralWalk(), program.readsPostImage());
        for (var cost : program.usage())
            System.out.printf(Locale.ROOT, "  %-16s %2d/%d instructions  %d/%d temporaries  %d table words%n",
                    cost.stage().id(), cost.instructions(), GraphicsProgram.MAX_INSTRUCTIONS, cost.temporaries(),
                    GraphicsProgram.MAX_TEMPORARIES, cost.tableWords());
        System.out.println("graphics_sha256=" + program.fingerprint());
        if (target != null) {
            Files.writeString(target, text, StandardOpenOption.CREATE_NEW);
            System.out.println(target.toAbsolutePath());
        }
    }

    private static boolean aov(Path file) {
        return file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".aov");
    }

    private static void develop(Path source, Path out, Map<String, String> options) throws IOException {
        if (Files.exists(out)) throw new IOException("Output already exists " + out);
        var override = SceneEdits.packOverride(options.remove("pack"), true);
        String view = options.remove("view"), exposure = options.remove("exposure");
        String display = options.remove("display"), weather = options.remove("weather");
        boolean look = toggle(options, "look");
        boolean denoise = switch (take(options, "denoiser", "none")) {
            case "none" -> false;
            case "oidn" -> true;
            default -> throw new IllegalArgumentException("Expected --denoiser none or oidn");
        };
        String albedo = options.remove("albedo"), normal = options.remove("normal");
        String space = options.remove("normal-space");
        if ("world".equals(space) && view == null)
            throw new IllegalArgumentException("World normals need --view for the camera axes");
        if (space != null && (!denoise || aov(source) || !space.equals("view") && !space.equals("world")))
            throw new IllegalArgumentException("Use --normal-space world|view with EXR denoising");
        done(options);
        if ((albedo != null || normal != null) && (!denoise || aov(source) || albedo == null || normal == null))
            throw new IllegalArgumentException("Specify both guides for an EXR with --denoiser oidn");

        float[] camera = null;
        float gain = 1;
        FilmImage image;
        if (aov(source)) {
            FilmFrame frame = FilmFrame.read(source);
            camera = frame.camera();
            gain = frame.exposure();
            image = new FilmImage(frame.w(), frame.h(), 3, frame.beauty());
            if (denoise) image = image.denoise(new FilmImage(frame.w(), frame.h(), 3, frame.albedo()),
                    new FilmImage(frame.w(), frame.h(), 3, frame.normal()), camera, source);
        } else {
            image = FilmImage.rgb(source);
        }
        if (view != null) {
            Path path = Path.of(view);
            if (aov(path)) {
                FilmFrame frame = FilmFrame.metadata(path);
                camera = frame.camera();
                gain = frame.exposure();
            } else {
                var scene = SceneSnapshot.readView(path);
                camera = scene.camera();
                gain = scene.exposure();
            }
        }
        if (camera == null) camera = new float[32];
        if (exposure != null) gain = Float.parseFloat(exposure);
        if (!Float.isFinite(gain) || gain < 0) throw new IllegalArgumentException("Invalid --exposure");
        if (denoise && !aov(source)) {
            Path a = albedo == null ? source.resolveSibling("albedo.exr") : Path.of(albedo);
            Path n = normal == null ? source.resolveSibling("normal.exr") : Path.of(normal);
            FilmImage guide = FilmImage.rgb(n);
            if (!"view".equals(space) && view != null) guide = guide.viewNormals(camera);
            image = image.denoise(FilmImage.rgb(a), guide, camera, source);
        }
        if (weather != null) image = image.withWeather(FilmImage.weather(Path.of(weather)));
        camera = override.apply(camera);
        if (display != null) camera = Environment.from(camera).perceptualDisplay(SceneEdits.perceptual(display)).snapshot();
        image.savePng(out, gain, camera, look);
        System.out.printf(Locale.ROOT, "%dx%d, exposure %.6f, %s, %s%n", image.width(), image.height(), gain,
                Environment.hasPerceptualDisplay(camera) ? "perceptual" : "classic", out);
    }

    static void media(OfflineSettings s, Map<String, String> options) {
        String fog = options.get("height-fog");
        String water = options.remove("water-turbidity");
        if (fog == null && water == null) return;
        if (fog != null) {
            var layer = dev.spectralgi.api.HeightFog.parse(fog);
            s.fogDensity = layer.extinction();
            s.fogHeight = layer.baseY();
            s.fogFalloff = layer.falloff();
            s.fogAnisotropy = layer.anisotropy();
            // A zero explicitly removes any captured layer in SceneEdits.
            if (s.fogDensity != 0) options.remove("height-fog");
        }
        if (water != null) s.waterTurbidity = Float.parseFloat(water);
        // Apply the extension API's ranges to native renders as well.
        s.rayOptions();
    }

    static void transport(OfflineSettings s, Map<String, String> options) {
        if (options.containsKey("volumes")) s.volumes = toggle(options, "volumes");
        if (options.containsKey("dispersion")) s.dispersion = toggle(options, "dispersion");
        if (options.containsKey("water-dispersion")) s.waterDispersion = toggle(options, "water-dispersion");
        String filter = options.remove("filter-radius");
        if (filter != null) s.filterRadius = SceneEdits.number("filter-radius", filter, .5f, 2.5f);
        if (!options.containsKey("light-samples") && !options.containsKey("manifold")) return;
        if (s.adaptive || s.external() || (s.integrator != OfflineSettings.Integrator.PATH
                && s.integrator != OfflineSettings.Integrator.BRANCHED))
            throw new IllegalArgumentException("--light-samples and --manifold require path or branched");
        if (options.containsKey("manifold")) s.manifold = toggle(options, "manifold");
        if (options.containsKey("light-samples")) s.lightSamples = integer(options.remove("light-samples"), 1, 16);
    }

    static RenderQueue.Job renderJob(Path source, String name, Map<String, String> options, boolean sequence)
            throws IOException {
        if (!name.matches("[a-zA-Z0-9_-]{1,100}")) throw new IllegalArgumentException("Invalid photo name");
        RenderQueue.Job job = new RenderQueue.Job();
        job.headless = true;
        job.id = name;
        job.scene = source;
        if (sequence) {
            job.type = "cinema";
            job.settings = OfflineSettings.cinema();
            job.settings.fps = integer(take(options, "fps", "30"), 1, 1000);
        }
        OfflineSettings s = job.settings;
        if (options.containsKey("size")) {
            int[] size = dimensions(options.remove("size"), 0, 0);
            s.width = size[0];
            s.height = size[1];
        }
        media(s, options);
        s.samples = integer(take(options, "samples", Integer.toString(s.samples)), 1, 100_000_000);
        s.seed = integer(take(options, "seed", "1"), 0, 16_777_215);
        s.devices = OfflineSettings.Devices.valueOf(take(options, "device", "gpu").toUpperCase(Locale.ROOT));
        String integrator = take(options, "integrator", "adaptive");
        s.adaptive = integrator.equals("adaptive") || integrator.equals("unbiased");
        s.adaptiveMerging = integrator.equals("adaptive");
        if (options.containsKey("adaptive-water")) {
            if (!s.adaptive) throw new IllegalArgumentException("--adaptive-water needs --integrator adaptive or unbiased");
            s.adaptiveWater = toggle(options,"adaptive-water");
        }
        if (options.containsKey("adaptive-canopy")) {
            if (!s.adaptive) throw new IllegalArgumentException("--adaptive-canopy needs --integrator adaptive or unbiased");
            s.adaptiveCanopy = toggle(options,"adaptive-canopy");
        }
        if (integrator.contains(":")) {
            if (s.devices != OfflineSettings.Devices.GPU)
                throw new IllegalArgumentException("An extension uses GPU ray queries. Choose --device gpu");
            IntegratorProviders.loadHeadless(integrator);
            s.provider = integrator;
        } else if (!s.adaptive) s.integrator = OfflineSettings.Integrator.valueOf(integrator.toUpperCase(Locale.ROOT));
        transport(s, options);
        s.denoiser = switch (take(options, "denoiser", sequence ? "temporal" : "oidn")) {
            case "temporal" -> {
                if (!sequence) throw new IllegalArgumentException("Temporal denoising requires a sequence");
                yield OfflineSettings.Denoiser.OPTIX_TEMPORAL;
            }
            case "oidn" -> OfflineSettings.Denoiser.OIDN;
            case "none" -> OfflineSettings.Denoiser.NONE;
            default -> throw new IllegalArgumentException("Unknown --denoiser");
        };
        s.look = toggle(options, "look");
        Lens lens = new Lens(Float.parseFloat(take(options, "focus", "5")), Float.parseFloat(take(options, "f-stop", "0")),
                Float.parseFloat(take(options, "sensor-width", "36")), integer(take(options, "blades", "0"), 0, 16),
                Float.parseFloat(take(options, "blade-angle", "0")), Float.parseFloat(take(options, "squeeze", "1")));
        if (!lens.enabled() && !lens.equals(Lens.PINHOLE))
            throw new IllegalArgumentException("Specify a positive --f-stop to enable the lens");
        s.lens = lens;
        if (s.external()) IntegratorProviders.validate(s);
        return job;
    }

    private static void cinema(Path source, String name, Map<String, String> options) throws IOException {
        if (!Files.isRegularFile(source.resolve("base.sgscene"))) throw new IOException("Missing base.sgscene in " + source);
        var job = renderJob(source, name, options, true);
        var override = SceneEdits.cameraOverride(options);
        var plan = CinemaPlan.take(job.settings, options);
        done(options);
        CinemaIndex.reserve(job.output(), plan.resume());
        NativeBridge.loadOffline();
        try {
            Cinema.render(job, () -> false, override, plan);
            System.out.println(job.output().toAbsolutePath());
        } finally {
            NativeBridge.offlineClose();
        }
    }

    private static void photo(Path source, String name, Map<String, String> options) throws IOException {
        var job = renderJob(source, name, options, false);
        switch (take(options,"output","full")) {
            case "full" -> { }
            case "png" -> job.settings.exr = false;
            case "exr" -> job.settings.png = false;
            default -> throw new IllegalArgumentException("Expected --output full, png or exr");
        }
        if (options.containsKey("color-exr")) {
            job.settings.colorExr = toggle(options, "color-exr");
            if (!job.settings.exr && job.settings.colorExr)
                throw new IllegalArgumentException("--color-exr on needs --output full or exr");
        }
        boolean keep = toggle(options, "keep-film");
        String film = options.remove("resume-from");
        var request = new RenderCheckpoint.Request(film == null ? null : Path.of(film), keep);
        String exposure = take(options, "exposure", "captured");
        if (exposure.equals("auto")) throw new IllegalArgumentException("A still uses --exposure captured or a multiplier");
        String signal = options.remove("pause-file");
        Path pause = signal == null ? null : Path.of(signal);
        if (signal != null && (signal.isBlank() || !RenderQueue.resumable(job.settings)))
            throw new IllegalArgumentException("--pause-file requires a file name and a resumable integrator");
        var edits = SceneEdits.take(options);
        done(options);
        if (Files.exists(job.output())) throw new IOException("Choose a fresh photo name " + job.output());
        if (pause != null && Files.isRegularFile(pause)) {
            reportPause(job);
            return;
        }
        SceneSnapshot scene = SceneSnapshot.load(source);
        edits.apply(scene);
        if (!exposure.equals("captured")) scene.exposure = LivePreview.exposure(exposure, scene.exposure);
        NativeBridge.loadOffline();
        try {
            RenderQueue.renderPhoto(job, scene, request, () -> pause != null && Files.isRegularFile(pause));
            if (pause != null && job.samples < job.settings.samples) reportPause(job);
            else System.out.println(job.output().toAbsolutePath());
        } finally {
            NativeBridge.offlineClose();
        }
    }

    private static void reportPause(RenderQueue.Job job) {
        System.out.println("[SpectralGI] photo paused " + job.id + " samples=" + job.samples);
    }

    static boolean toggle(Map<String, String> options, String name) {
        return switch (take(options, name, "off")) {
            case "on" -> true;
            case "off" -> false;
            default -> throw new IllegalArgumentException("Expected --" + name + " on or off");
        };
    }

    static int[] dimensions(String size, int width, int height) {
        if (size != null) {
            String[] xy = size.split("[xX]", -1);
            if (xy.length != 2) throw new IllegalArgumentException("Expected --size WxH");
            width = integer(xy[0], 1, 32768);
            height = integer(xy[1], 1, 32768);
        }
        if (width < 1 || height < 1 || (long)width * height > Integer.MAX_VALUE / 16)
            throw new IllegalArgumentException("Invalid frame dimensions, use --size WxH");
        return new int[]{width, height};
    }
    static int integer(String text, int min, int max) {
        int value = Integer.parseInt(text);
        if (value < min || value > max) throw new IllegalArgumentException("Expected " + min + ".." + max + ", got " + text);
        return value;
    }
    static String take(Map<String, String> options, String name, String fallback) {
        String value = options.remove(name);
        return value == null ? fallback : value;
    }
    static void done(Map<String, String> options) {
        if (!options.isEmpty()) throw new IllegalArgumentException("Unexpected options " + options.keySet());
    }
}
