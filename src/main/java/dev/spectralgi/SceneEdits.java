package dev.spectralgi;

import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.CameraTrack;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.HeightFog;
import dev.spectralgi.api.LeafOptics;
import dev.spectralgi.api.PackFile;
import dev.spectralgi.api.Pigment;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.SnowCoating;
import dev.spectralgi.api.WeatherTrack;
import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/** Scene-level headless edits. No implicit reclassification of archived views. */
record SceneEdits(SceneEdits.CameraEdit view, String medium, String coverage, String weather,
                  double seconds, CameraTrack.Key pose, boolean requested) {
    /** Each recorded frame can use a different floating origin. */
    @FunctionalInterface
    interface CameraEdit {
        CameraEdit IDENTITY = (camera, x, z) -> camera;
        float[] apply(float[] camera, double originX, double originZ);
    }

    static SceneEdits take(Map<String, String> options) throws IOException {
        int before = options.size();
        var view = cameraOverride(options);
        String medium = options.remove("camera-medium"), coverage = options.remove("landscape");
        String weather = options.remove("weather-track"), time = options.remove("at");
        String track = options.remove("track");
        if ((weather == null && track == null) != (time == null))
            throw new IllegalArgumentException("Choose --track or --weather-track with --at <seconds>");
        double seconds = time == null ? 0 : Double.parseDouble(time);
        if (!Double.isFinite(seconds)) throw new IllegalArgumentException("Nonfinite --at time");
        CameraTrack.Key pose = null;
        if (track != null) {
            CameraTrack path = CameraTrack.load(Path.of(track));
            if (!path.active()) throw new IOException("Empty camera track " + track);
            pose = path.at(seconds);
        }
        return new SceneEdits(view, medium, coverage, weather, seconds, pose, options.size() != before);
    }

    void apply(SceneSnapshot scene) throws IOException {
        scene.camera = view.apply(scene.camera, scene.originX, scene.originZ);
        if (weather != null) {
            WeatherTrack track = WeatherTrack.load(Path.of(weather), scene.camera);
            if (!track.active()) throw new IOException("Empty weather track " + weather);
            scene.camera = track.apply(seconds, scene.camera);
        }
        if (pose != null) {
            scene.camera = scene.camera.clone();
            pose.apply(scene.camera, scene.originX, scene.originZ);
        }
        if (medium != null) scene.setCameraMedium(switch (medium) {
            case "air" -> 0;
            case "water" -> 3;
            case "probe" -> probe(scene);
            default -> {
                if (!medium.matches("0[xX][0-9a-fA-F]{8}"))
                    throw new IllegalArgumentException("Expected --camera-medium probe, air, water or 0xRRGGBBKK");
                yield Integer.parseUnsignedInt(medium.substring(2), 16);
            }
        });
        if (coverage != null) landscape(scene, coverage);
    }

    private static int probe(SceneSnapshot scene) {
        try (var rays = RayScene.open(scene)) { return rays.probeEyeMedium(); }
    }

    static void inspect(SceneSnapshot scene, String check) {
        if (check != null && !check.equals("probe"))
            throw new IllegalArgumentException("inspect only accepts --camera-medium probe");
        GraphicsProgram program = GraphicsProgram.embedded(scene.camera);
        System.out.printf(Locale.ROOT, "%dx%d, %d sections, %d quads, exposure %.6f, HDRI %dx%d%n",
                scene.width, scene.height, scene.sections.size(),
                scene.sections.stream().mapToLong(SceneSnapshot.Section::count).sum(),
                scene.exposure, scene.hdriW, scene.hdriH);
        System.out.println("Display " + (Environment.hasPerceptualDisplay(scene.camera) ? "perceptual" : "classic"));
        if (scene.liveDisplay != null) System.out.println("Captured " + scene.liveDisplay);
        var environment = Environment.from(scene.camera);
        if (environment.snowCoating() != null) System.out.println(environment.snowCoating());
        var bubbles = environment.bubbles();
        if (bubbles.active()) System.out.printf(Locale.ROOT, "Bubble strengths %.3f,%.3f, authored clouds %d%n",
                bubbles.falls(), bubbles.wake(), bubbles.volumes().size());
        if (!environment.fogVolumes().isEmpty()) System.out.println("Local fog volumes " + environment.fogVolumes().size());
        if (environment.cloudIce() >= 0)
            System.out.printf(Locale.ROOT, "Smooth ice fraction %.4f, whitecaps %.3f%n", environment.cloudIce(), environment.whitecaps());
        else
            System.out.printf(Locale.ROOT, "Cloud radius %.3f um, whitecaps %.3f%n", environment.cloudRadius(), environment.whitecaps());
        System.out.printf(Locale.ROOT, "Convection %s, drift %.5f %.5f blocks%n",
                environment.convection() ? "on" : "off", environment.cloudDisplacementX(), environment.cloudDisplacementZ());
        System.out.println("Stages " + new TreeSet<>(program.stages()));
        try {
            var key = CameraTrack.Key.fromCamera(0, scene.camera, scene.originX, scene.originZ);
            System.out.println("Camera key " + key.line());
        } catch (IllegalArgumentException unavailable) {
            System.out.println("Camera key unavailable (" + unavailable.getMessage() + ")");
        }
        System.out.printf(Locale.ROOT, "Camera medium 0x%08x, underwater %b%n",
                scene.cameraMedium, scene.camera[19] > .5f);
        if (check != null) {
            int estimate = probe(scene);
            System.out.printf(Locale.ROOT, "Geometry estimate 0x%08x%n", estimate);
            boolean underwater = (estimate & 255) == 3;
            if (estimate != scene.cameraMedium || underwater != (scene.camera[19] > .5f))
                System.out.println("Camera medium differs from the geometry estimate. "
                        + "Verify the camera position, then try --camera-medium probe on a preview or bake a new scene.");
        }
        inspectMaterials(scene);
        System.out.println("Scene SHA-256 " + scene.fingerprint());
    }

    /** Before pack overrides or any per-texel metal mask. Keep the scene buffers untouched. */
    private static void inspectMaterials(SceneSnapshot scene) {
        var pigments = new java.util.EnumMap<Pigment, Long>(Pigment.class);
        var leaves = new java.util.EnumMap<LeafOptics, Long>(LeafOptics.class);
        for (var section : scene.sections) {
            var words = section.quads().duplicate().order(ByteOrder.nativeOrder());
            for (int i = 0; i < section.count(); ++i) {
                int material = words.getInt(i * 100 + 96);
                var pigment = Pigment.attached(material);
                if (pigment != Pigment.GENERIC) pigments.merge(pigment, 1L, Long::sum);
                var leaf = LeafOptics.attached(material);
                if (leaf != LeafOptics.NONE) leaves.merge(leaf, 1L, Long::sum);
            }
        }
        System.out.println("Attached pigments (quads) " + pigments);
        System.out.println("Leaf optics (quads) " + leaves);
    }

    private static void landscape(SceneSnapshot scene, String mode) {
        switch (mode) {
            case "fit" -> {
                if (!scene.fitLandscape())
                    throw new IllegalArgumentException("Fitting needs an above-water sky view with captured terrain proxies");
            }
            case "off" -> {
                if (scene.camera.length >= Environment.FLOATS)
                    scene.camera = Environment.from(scene.camera).landscape().snapshot();
            }
            default -> throw new IllegalArgumentException("Expected --landscape fit or off");
        }
    }

    private static final Map<String, BiConsumer<Environment, Boolean>> SWITCHES = Map.of(
            "convection", Environment::convection,
            "rough-diffuse", Environment::roughDiffuse,
            "rough-glass", Environment::roughGlass,
            "natural-water", Environment::naturalWater,
            "wet-surfaces", Environment::wetSurfaces,
            "aerial", Environment::aerialPerspective,
            "stellar-sky", Environment::stellarSky);

    static float number(String key, String text, float min, float max) {
        float value = Float.parseFloat(text);
        if (!(value >= min && value <= max))
            throw new IllegalArgumentException("Expected --" + key + " in [" + min + ", " + max + "]");
        return value;
    }

    private static void lighting(Map<String, String> options, List<Consumer<Environment>> edits) {
        String sky = options.remove("sky"), sun = options.remove("sun"), moon = options.remove("moon-phase");
        if (sky != null) {
            boolean on = !sky.equals("off");
            float turbidity = on ? number("sky", sky, 1, 12) : 1;
            edits.add(env -> env.sky(on, turbidity));
        }
        if (sun != null) {
            String[] v = sun.split(",", -1);
            if (v.length != 5) throw new IllegalArgumentException("Expected --sun x,y,z,daylight,moon");
            float x = Float.parseFloat(v[0]), y = Float.parseFloat(v[1]), z = Float.parseFloat(v[2]);
            float day = number("sun", v[3], 0, 1), night = number("sun", v[4], 0, 1);
            edits.add(env -> env.sun(x, y, z, day, night));
        }
        String night = options.remove("night");
        if (night != null) {
            String[] v = night.split(",", -1);
            if (v.length != 2) throw new IllegalArgumentException("Expected --night stars,aurora");
            float stars = number("night", v[0], 0, 8), aurora = number("night", v[1], 0, 8);
            edits.add(env -> env.night(stars, aurora));
        }
        if (moon != null) {
            int phase = Headless.integer(moon, -1, 7);
            edits.add(env -> env.moonPhase(phase));
        }
        String diameter = options.remove("moon-diameter");
        if (diameter != null) {
            float degrees = number("moon-diameter", diameter, .1f, Environment.MAX_MOON_DIAMETER);
            edits.add(env -> env.moonDiameter(degrees));
        }
    }

    private static void surfaceAndAir(Map<String, String> options, List<Consumer<Environment>> edits) {
        for (var entry : SWITCHES.entrySet()) {
            if (!options.containsKey(entry.getKey())) continue;
            boolean enabled = Headless.toggle(options, entry.getKey());
            edits.add(env -> entry.getValue().accept(env, enabled));
        }
        String display = options.remove("display");
        if (display != null) {
            boolean on = perceptual(display);
            edits.add(env -> env.perceptualDisplay(on));
        }
        String drops = options.remove("cloud-radius"), ice = options.remove("cloud-ice");
        if (drops != null && ice != null)
            throw new IllegalArgumentException("Choose one of --cloud-radius and --cloud-ice");
        if (drops != null) {
            float radius = Float.parseFloat(drops);
            edits.add(env -> env.cloudRadius(radius));
        }
        if (ice != null) {
            float smooth = number("cloud-ice", ice, 0, 1);
            edits.add(env -> env.cloudIce(smooth));
        }
        String foam = options.remove("whitecaps"), diffusion = options.remove("subsurface");
        if (foam != null) {
            float strength = number("whitecaps", foam, 0, 3);
            edits.add(env -> env.whitecaps(strength));
        }
        if (diffusion != null) {
            float strength = number("subsurface", diffusion, 0, 1);
            edits.add(env -> env.subsurface(strength));
        }
        String snow = options.remove("snow-coating"), layer = options.remove("height-fog");
        if (snow != null) {
            SnowCoating coating = SnowCoating.parse(snow);
            edits.add(env -> env.snowCoating(coating));
        }
        if (layer != null) {
            HeightFog fog = HeightFog.parse(layer);
            edits.add(env -> env.heightFog(fog));
        }
    }

    static CameraEdit cameraOverride(Map<String, String> options) throws IOException {
        var pack = packOverride(options.remove("pack"), false);
        var edits = new ArrayList<Consumer<Environment>>();
        lighting(options, edits);
        surfaceAndAir(options, edits);
        // Validate before reserving a new film or starting a long sequence.
        var probe = Environment.from(new float[32]);
        for (var edit : edits) edit.accept(probe);
        String volumes = options.remove("fog-volumes"), clouds = options.remove("bubble-volumes");
        String bubbles = options.remove("bubbles");
        BubbleField sources = bubbles == null ? null : BubbleField.parse(bubbles);
        if (clouds != null) FogVolume.parse(clouds, 0, 0);
        if (volumes != null) FogVolume.parse(volumes, 0, 0);
        if (edits.isEmpty() && volumes == null && clouds == null && sources == null)
            return (camera, x, z) -> pack.apply(camera);
        return (camera, x, z) -> {
            var env = Environment.from(pack.apply(camera));
            for (var edit : edits) edit.accept(env);
            if (sources != null || clouds != null) {
                var old = env.bubbles();
                var gains = sources == null ? old : sources;
                env.bubbles(gains.withVolumes(clouds == null ? old.volumes() : FogVolume.parse(clouds, x, z)));
            }
            if (volumes != null) env.fogVolumes(FogVolume.parse(volumes, x, z));
            return env.snapshot();
        };
    }

    static boolean perceptual(String display) {
        return switch (display) {
            case "classic" -> false;
            case "perceptual" -> true;
            default -> throw new IllegalArgumentException("Expected --display classic or perceptual");
        };
    }

    static UnaryOperator<float[]> packOverride(String pack, boolean postOnly) throws IOException {
        if (pack == null) return UnaryOperator.identity();
        if (pack.equals("none")) return GraphicsProgram.EMPTY::apply;
        Path path = Path.of(pack);
        if (!Files.isRegularFile(path)) throw new IOException("Missing graphics pack " + path);
        PackFile file = new PackFile(path);
        file.reload();
        if (file.error() != null) throw new IOException(file.error());
        // Freeze the override at the beginning of the job, but retain the recorded
        // stages of each individual frame (dimensions, transitions, sensor changes).
        GraphicsProgram override = file.current();
        if (postOnly && override.stages().stream().anyMatch(stage -> stage != GraphicsProgram.Stage.POST))
            throw new IllegalArgumentException("Develop accepts post only. Other stages require a render");
        return camera -> GraphicsProgram.embedded(camera).overlay(override).apply(camera);
    }
}
