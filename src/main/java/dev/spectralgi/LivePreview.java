package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.WeatherTrack;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;
import static dev.spectralgi.Headless.*;

/** One live renderer for an entire shot. Read pixels back only at output times. */
final class LivePreview {
    private LivePreview() {}

    static void render(SceneSnapshot scene, Path out, Map<String, String> options, String source) throws IOException {
        WeatherTrack weather = source == null ? null : WeatherTrack.load(Path.of(source), scene.camera);
        if (weather != null && !weather.active()) throw new IOException("Empty weather track " + source);
        run(scene, out, options, weather, null);
    }

    private static Path file(Path dir, String name, String override) throws IOException {
        if (override == null) return dir.resolve(name);
        Path path = Path.of(override);
        if (!Files.isRegularFile(path)) throw new IOException("Missing track " + path);
        return path;
    }

    static void recording(Path dir, Path out, Map<String,String> options) throws IOException {
        Path pose = file(dir,"track.txt",options.remove("track"));
        Path weather = file(dir,"weather.txt",options.remove("weather-track"));
        var scene = SceneSnapshot.load(dir.resolve("base.sgscene"));
        var edit = SceneEdits.cameraOverride(options);
        scene.camera = edit.apply(scene.camera, scene.originX, scene.originZ);
        try (var shot = new ShotPlayback(dir,scene,edit,pose,weather)) {
            run(scene,out,options,shot.weather,shot);
        }
    }

    /** A single gain for every draw of a replay, including its warmup and track edits. */
    static LiveTransport transport(String mode, String level) {
        if ("rgb".equals(mode)) {
            if (level != null && !"full".equals(level))
                throw new IllegalArgumentException("Spectral sampling needs --transport spectral");
            return LiveTransport.RGB;
        }
        if (mode != null && !"spectral".equals(mode))
            throw new IllegalArgumentException("Expected --transport rgb|spectral");
        if (level == null) return mode == null ? LiveTransport.RGB : LiveTransport.FULL;
        if ("rgb".equals(level)) throw new IllegalArgumentException("Expected --sampling full, balanced or fast");
        return LiveTransport.parse(level);
    }

    static float exposure(String option, float recorded) {
        if (option == null) return -1;
        if (option.equals("auto")) return 0;
        float gain = option.equals("captured") ? recorded : Float.parseFloat(option);
        if (!(gain > 0 && gain <= 4096))
            throw new IllegalArgumentException("Expected --exposure auto, captured or a multiplier in (0,4096]");
        return gain;
    }

    private static void awaitPrograms(int flags, GraphicsProgram program) throws IOException {
        long start = System.nanoTime(), notice = 10;
        while (!NativeBridge.prepareLive(flags, program, true)) {
            long elapsed = (System.nanoTime() - start) / 1_000_000_000L;
            if (elapsed >= notice) {
                System.out.printf(Locale.ROOT, "Waiting for live OptiX programs, %d s elapsed%n", elapsed);
                notice = elapsed + 15;
            }
            try { Thread.sleep(8); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while preparing the spectral preview", e);
            }
        }
    }

    /** A real launch consumes the pending compiler results and surfaces link failures.
     * OptiX decides whether another process can reuse the compiled programs. */
    static void warmup(Map<String,String> options) throws IOException {
        var mode = transport(take(options, "transport", "spectral"), null);
        boolean dispersion = !options.containsKey("dispersion") || toggle(options, "dispersion");
        var pack = SceneEdits.packOverride(options.remove("pack"), false);
        done(options);
        float[] view = new float[32];
        view[1] = 78; view[4] = view[6] = 1; view[11] = -1;
        view[12] = .65f; view[13] = 1; view[15] = -1;
        view[23] = 128; view[27] = 1; view[29] = 1;
        float[] camera = pack.apply(Environment.from(view).sky(true, 2.2f).night(1, 0).snapshot());
        var program = GraphicsProgram.embedded(camera);
        int flags = mode.flags(1 | (dispersion ? 4 : 0), program);
        String walk = (flags & NativeBridge.SPECTRAL_WALK) != 0 ? "spectral" : "rgb";
        System.out.printf(Locale.ROOT, "Preparing live %s, dispersion %s, stages %s%n",
                walk, dispersion ? "on" : "off", program.stages());
        long start = System.nanoTime();
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1, 1, ByteBuffer.allocateDirect(4).putInt(0, -1));
            awaitPrograms(flags, program);
            int size = 32;
            NativeBridge.render(0, size, size, camera, flags, 3, 0);
            var pixels = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder());
            NativeBridge.readLinear(pixels);
            for (int i = 0; i < size * size; i++) for (int c = 0; c < 3; c++)
                if (!Float.isFinite(pixels.getFloat(16 * i + 4 * c)))
                    throw new IOException("Non-finite live sky sample at pixel " + i);
            System.out.printf(Locale.ROOT, "Live %s ready, %dx%d sky probe in %.3f s%n",
                    walk, size, size, (System.nanoTime() - start) * 1e-9);
        } finally {
            NativeBridge.close();
        }
    }

    private static void run(SceneSnapshot scene, Path out, Map<String,String> options,
                            WeatherTrack weather, ShotPlayback shot) throws IOException {
        int[] size = dimensions(options.remove("size"), scene.width, scene.height);
        int w = size[0], h = size[1];
        int fps = 1, first = 0, count = 1, passes;
        var output = LiveTimings.Output.parse(take(options,"output","png"));
        Path linear = null;
        if (weather == null && options.containsKey("linear")) {
            linear = Path.of(options.remove("linear")).toAbsolutePath().normalize();
            if (!linear.toString().toLowerCase(Locale.ROOT).endsWith(".exr"))
                throw new IOException("Expected --linear <new.exr>");
            if (linear.equals(out.toAbsolutePath().normalize()) || Files.exists(linear))
                throw new IOException("Choose a separate new EXR path " + linear);
        }
        int warmup = integer(take(options,"warmup",weather == null ? "0" : "30"),0,1_000_000);
        if (weather == null) {
            passes = integer(take(options, "frames", "180"), 1, 1_000_000);
        } else {
            if (shot != null && options.containsKey("interpolate") && toggle(options, "interpolate"))
                shot.interpolate();
            fps = integer(take(options, "fps", "24"), 1, 1000);
            passes = integer(take(options, "passes", "1"), 1, 1_000_000);
            double frames = shot == null ? Math.floor(weather.duration() * fps + 1e-5) + 1 : shot.length(fps,0);
            if (!(frames <= Integer.MAX_VALUE)) throw new IllegalArgumentException("Sequence too long");
            count = (int)frames;
            first = integer(take(options, "first-frame", "0"), 0, count-1);
            count = integer(take(options, "end-frame", Integer.toString(count)), first+1, count);
        }
        var saved = scene.liveTiers;
        var tiers = new SceneSnapshot.LiveTiers(
                Float.parseFloat(take(options, "tier-distance", Float.toString(saved.distance()))),
                integer(take(options, "far-bounces", Integer.toString(saved.farBounces())), 1, 12),
                Float.parseFloat(take(options, "coverage-band", Float.toString(saved.coverageBand()))),
                Float.parseFloat(take(options, "light-range", Float.toString(saved.lightRange()))));
        String look = take(options, "look", "on");
        var display = LiveDisplay.select(look, options.remove("fog"), scene.liveDisplay);
        String exposureOption = options.remove("exposure");
        if (look.equals("captured") && exposureOption == null) exposureOption = "captured";
        float gain = exposure(exposureOption, scene.exposure);
        int bounces = integer(take(options, "bounces", "12"), 1, 12);
        boolean dispersion = !options.containsKey("dispersion") || toggle(options, "dispersion");
        var requested = transport(options.remove("transport"), options.remove("sampling"));
        var program = GraphicsProgram.embedded(scene.camera);
        int flags = requested.flags(1 | 2 | 8 | 128 | 256 | 512 | (dispersion ? 4 : 0), program);
        boolean spectral = (flags & NativeBridge.SPECTRAL_WALK) != 0;
        if (spectral && requested == LiveTransport.RGB)
            System.out.println("Using wavelength transport for the active graphics pack.");
        if ((requested == LiveTransport.BALANCED || requested == LiveTransport.FAST) &&
                (flags & (NativeBridge.SPECTRAL_BALANCED | NativeBridge.SPECTRAL_FAST)) == 0)
            System.out.println("Using the pack's roulette stage at full sampling.");
        int quality = switch (take(options, "dlss", "off")) {
            case "off" -> -1;
            case "performance" -> 0;
            case "balanced" -> 1;
            case "quality" -> 2;
            case "ultra-performance" -> 3;
            default -> throw new IllegalArgumentException("Unknown --dlss mode");
        };
        done(options);
        NativeBridge.load();
        try {
            scene.uploadRealtime(tiers);
            float[] c = scene.camera.clone();
            c[13] = (float)w / h;
            int[] internal = quality < 0 ? size : NativeBridge.dlss(w, h, quality);
            if (internal == null) throw new IllegalStateException(NativeBridge.dlssStatus());
            NativeBridge.look(display.bloom(), display.night());
            display.fog().apply();
            if (look.equals("captured")) System.out.println("Replaying " + display);
            if (spectral) {
                // Keep a requested warmup free of late shader links. An
                // untimed single frame can still use the inline walk.
                if (warmup > 0 && dispersion) awaitPrograms(flags, program);
                else NativeBridge.prepareLive(flags, program);
            }
            System.out.printf(Locale.ROOT, "Live transport %d, bounces %d, dispersion %s%n", flags, bounces, dispersion ? "on" : "off");
            if (weather != null) {
                Files.createDirectories(out.getParent());
                Files.createDirectory(out);
                if (weather.active()) Files.writeString(out.resolve("weather.txt"), weather.source());
                if (shot != null && shot.poses.active()) Files.writeString(out.resolve("track.txt"), shot.poses.source());
            }
            var frame = output == LiveTimings.Output.TIMINGS ? null : new Readback(w, h);
            double[] ms = weather == null ? new double[passes] : null;
            var geometry = new ReplayGeometry();
            try (var times = output.open(out,weather != null,internal,size)) {
                for (int f = first; f < count; ++f) {
                    long prepare = times != null ? System.nanoTime() : 0;
                    double t = f / (double)fps;
                    float[] camera;
                    int medium = scene.cameraMedium;
                    if (shot == null) camera = weather == null ? c : weather.apply(t, c);
                    else {
                        var view = shot.advance(t, (float)w/h, false, geometry);
                        camera = view.camera();
                        NativeBridge.origin(view.originX(), view.originZ());
                        geometry.advance();
                        medium = shot.probeInFrame() ? NativeBridge.PROBE_CAMERA
                                : shot.medium(camera,NativeBridge.liveMediumAt(camera[0],camera[1],camera[2]));
                    }
                    if (look.equals("off") && camera.length >= Environment.FLOATS)
                        camera = Environment.from(camera).highlights(0).snapshot();
                    if (gain >= 0) camera[27] = gain;
                    for (int k = f == first ? -warmup : 0; k < passes; ++k) {
                        long start = times != null ? System.nanoTime() : 0;
                        double elapsed = NativeBridge.renderAt(0, internal[0], internal[1], camera,
                                flags, bounces, 320, medium);
                        if (medium == NativeBridge.PROBE_CAMERA) {
                            medium = NativeBridge.frameMedium(false);
                            camera[19] = (medium & 255) == 3 ? 1 : 0;
                        }
                        geometry.settle();
                        if (times != null) {
                            long end = System.nanoTime();
                            int effective = NativeBridge.frameMedium(false);
                            times.draw(f,t,k,f==first,elapsed,prepare!=0 ? start-prepare : 0,
                                    end-start,NativeBridge.exposure(),effective);
                            prepare = 0;
                        }
                        if (ms != null && k >= 0) ms[k] = elapsed;
                    }
                    if (quality >= 0 && !NativeBridge.dlssActive()) throw new IllegalStateException(NativeBridge.dlssStatus());
                    if (frame != null)
                        frame.write(weather == null ? out : out.resolve(String.format(Locale.ROOT,"frame-%05d.png", f)),
                                display.inMedium(NativeBridge.frameMedium(false)));
                }
            }
            if (linear != null) {
                ExrWriter.writeReconstruction(linear, w, h);
                System.out.println(linear);
            }
            System.out.printf(Locale.ROOT, "Live light range %.1f, %d active faces, tier %.1f, far bounces %d, band %.1f%n",
                    tiers.lightRange(), NativeBridge.lightCount(), tiers.distance(), tiers.farBounces(), tiers.coverageBand());
            if (weather != null) {
                System.out.printf(Locale.ROOT, "%d live frames at %d fps, %dx%d -> %dx%d, %d passes per frame%n",
                        count-first, fps, internal[0], internal[1], w, h, passes);
            } else {
                int begin = passes / 3;
                Arrays.sort(ms, begin, passes);
                System.out.printf(Locale.ROOT, "%d frozen frames, %dx%d -> %dx%d, GPU p50 %.3f ms, exposure %.5f%n",
                        passes, internal[0], internal[1], w, h, ms[begin + (passes - begin) / 2], NativeBridge.exposure());
            }
        } finally {
            NativeBridge.close();
        }
    }

    private static final class Readback {
        final int w, h;
        final ByteBuffer rgba;
        final BufferedImage image;
        final int[] row;

        Readback(int width, int height) {
            w = width;
            h = height;
            rgba = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
            image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            row = new int[w];
        }

        void write(Path path, LiveDisplay display) throws IOException {
            rgba.clear();
            NativeBridge.readback(rgba);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int p = display.grade(rgba.getInt());
                    row[x] = ((p & 255) << 16) | (p & 0xff00) | (p >>> 16 & 255);
                }
                image.setRGB(0, h - 1 - y, w, 1, row, 0, w);
            }
            RenderIO.replace(path, false, stream -> {
                if (!ImageIO.write(image, "png", stream)) throw new IOException("PNG writer unavailable");
            });
        }
    }
}
