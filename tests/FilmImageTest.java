package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import javax.imageio.ImageIO;

public final class FilmImageTest {
    private static final int W = 37, H = 21, N = W * H;

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private interface Action { void run() throws Exception; }

    private static void reject(Action act) throws Exception {
        try {
            act.run();
            throw new AssertionError("Expected rejection");
        } catch (IOException | IllegalArgumentException expected) {}
    }

    private static SceneSnapshot scene() {
        SceneSnapshot view = new SceneSnapshot();
        view.width = W;
        view.height = H;
        view.exposure = 1.2f;
        view.hdriW = 2;
        view.hdriH = 1;
        view.hdri = new float[]{1,0,1,0,1,0};
        view.atlasW = view.pbrW = 4;
        view.atlasH = view.pbrH = 2;
        view.atlas = view.normal = view.spec = ByteBuffer.allocate(32);
        view.sections.add(new SceneSnapshot.Section(0,0,0,900,ByteBuffer.allocate(90000)));
        view.camera = GraphicsProgram.compile("spectralgi 1\npost=value.bgr").apply(
                Environment.from(new float[32]).perceptualDisplay(true).highlights(1).snapshot());
        return view;
    }

    private static void layout(Path dir, float[] source, float[] layer, SceneSnapshot view) throws Exception {
        Path beauty = dir.resolve("beauty.exr"), weather = dir.resolve("weather.exr");
        ExrWriter.write(beauty, W, H, source);
        ExrWriter.writeRgba(weather, W, H, FloatBuffer.wrap(layer));
        FilmImage film = FilmImage.rgb(beauty), rain = FilmImage.weather(weather);
        check(film.width() == W && film.height() == H && Arrays.equals(source,film.pixels()), "Signed RGB layout");
        check(Arrays.equals(layer,rain.pixels()), "Weather layout");
        FilmImage combined = film.withWeather(rain);
        check(Arrays.equals(combined.pixels(), WeatherLayer.blend(FloatBuffer.wrap(layer),source)), "Composite");
        check(Arrays.equals(film.pixels(),source), "Source changed");
        reject(() -> FilmImage.weather(beauty));
        reject(() -> FilmImage.rgb(weather));
        reject(() -> rain.withWeather(film));
        reject(() -> film.withWeather(new FilmImage(1,1,4,new float[4])));
        rain.pixels()[3] = Float.NaN;
        reject(() -> film.withWeather(rain));
        byte[] data = Files.readAllBytes(beauty);
        Path bad = dir.resolve("bad.exr");
        int first = data.length - H * (8 + W * 12);
        for (int pos : new int[]{0,4,27,first-8,first,first+4,data.length-W*12-8}) {
            byte[] damaged = data.clone();
            damaged[pos] ^= 1;
            Files.write(bad, damaged);
            reject(() -> FilmImage.rgb(bad));
        }
        Files.write(bad, Arrays.copyOf(data, first));
        reject(() -> FilmImage.rgb(bad));
        Path snapshot = dir.resolve("camera.sgscene");
        view.save(snapshot);
        var read = SceneSnapshot.readView(snapshot);
        check(read.exposure() == view.exposure && Arrays.equals(read.camera(), view.camera), "View metadata");
        check(SceneSnapshot.load(snapshot).sections.getFirst().count() == 900, "Full snapshot");
        byte[] corrupt = Files.readAllBytes(snapshot);
        corrupt[corrupt.length - 8] ^= 16;
        Files.write(bad, corrupt);
        reject(() -> SceneSnapshot.readView(bad));
        check(Arrays.equals(data,Files.readAllBytes(beauty)), "Original overwritten");

        Path baked = dir.resolve("baked.sgscene");
        Headless.main(new String[]{"bake", snapshot.toString(), baked.toString(), "--display", "classic"});
        var classic = SceneSnapshot.readView(baked);
        check(!Environment.hasPerceptualDisplay(classic.camera()) &&
                GraphicsProgram.embedded(classic.camera()).stages().contains(GraphicsProgram.Stage.POST),
                "Display override altered the pack");
        var original = SceneSnapshot.load(snapshot);
        String key = original.filmKey();
        Path edited = dir.resolve("underwater.sgscene");
        Headless.main(new String[]{"bake", snapshot.toString(), edited.toString(), "--camera-medium", "0x9fd4ff03"});
        var reef = SceneSnapshot.load(edited);
        check(reef.cameraMedium == 0x9fd4ff03 && reef.camera[19] == 1, "Water tint or flag missing");
        check(key.equals(SceneSnapshot.load(snapshot).filmKey()), "Edited original");
        float[] camera = original.camera;
        original.setCameraMedium(3);
        check(!key.equals(original.filmKey()) && camera[19] == 0, "Lost film identity or mutated aliased view");
        original.setCameraMedium(0x53505e02);
        check(original.camera[19] == 0 && !key.equals(original.filmKey()), "Glass left the view submerged");
        original.setCameraMedium(0);
        check(key.equals(original.filmKey()), "Reset did not restore original medium");
        reject(() -> Headless.main(new String[]{"inspect", snapshot.toString(), "--camera-medium", "water"}));
        for (String text : new String[]{"lava", "0x000000", "0x00000005", "0xff000000", "0x100000003"}) {
            Path invalid = dir.resolve("invalid.sgscene");
            reject(() -> Headless.main(new String[]{"bake", snapshot.toString(), invalid.toString(), "--camera-medium", text}));
            check(!Files.exists(invalid), "Invalid override wrote a scene");
        }
    }

    private static void process(Path dir, float[] rgb, float[] layer, SceneSnapshot view) throws Exception {
        Path file = dir.resolve("frame.aov");
        new FilmFrame(W,H,view.exposure,rgb,rgb,rgb,null,.5f,.5f,view.camera,null).write(file);
        String exr = dir.resolve("beauty.exr").toString(), name = dir.resolve("weather.exr").toString();
        Path a = dir.resolve("camera.png"), b = dir.resolve("film.png"), c = dir.resolve("display.png");
        Headless.main(new String[]{"develop",exr,a.toString(),"--view",dir.resolve("camera.sgscene").toString(),
                "--weather",name,"--look","on"});
        Headless.main(new String[]{"develop",file.toString(),b.toString(),"--look","on","--weather",name});
        float[] result = RenderQueue.displayLinear(WeatherLayer.blend(FloatBuffer.wrap(layer),rgb),W,H,
                view.exposure,true,view.camera);
        RenderQueue.writePng(c,W,H,result,1f);
        byte[] original = Files.readAllBytes(a);
        check(Arrays.equals(original,Files.readAllBytes(b)) && Arrays.equals(original,Files.readAllBytes(c)),
                "Develop differs between PNG, AOV and EXR");
        reject(() -> Headless.main(new String[]{"develop",exr,a.toString()}));
        reject(() -> FilmImage.rgb(Path.of(exr)).savePng(a,0,null,false));
        check(Arrays.equals(original,Files.readAllBytes(a)), "Overwrote output");
        Path dark = dir.resolve("dark.png");
        reject(() -> Headless.main(new String[]{"develop",exr,dark.toString(),"--exposure","NaN"}));
        Headless.main(new String[]{"develop",exr,dark.toString(),"--exposure","0","--view",file.toString()});
        check(ImageIO.read(dark.toFile()).getRGB(2,4) == 0xff000000, "Exposure");
    }

    private static void media() throws Exception {
        for (var s : new OfflineSettings[]{OfflineSettings.photo(), OfflineSettings.cinema()}) {
            var options = new HashMap<>(Map.of("height-fog", ".037,-5,4.25,-.3", "water-turbidity", ".18"));
            Headless.media(s, options);
            check(options.isEmpty(), "Unconsumed media option");
            var v = s.copy().rayOptions();
            check(v.fogDensity()==.037f && v.fogHeight()==-5 && v.fogFalloff()==4.25f &&
                    v.fogAnisotropy()==-.3f && v.waterTurbidity()==.18f && v.volumes(), "Media override");
        }
        var path = OfflineSettings.photo();
        path.adaptive = false;
        path.integrator = OfflineSettings.Integrator.PATH;
        var settings = new HashMap<>(Map.of("water-dispersion", "on", "dispersion", "off", "volumes", "off",
                "light-samples", "3", "filter-radius", "1.25", "manifold", "on"));
        Headless.transport(path, settings);
        var transport = path.copy().toNative(0);
        check(settings.isEmpty() && transport[2]==3 && transport[6]==0 && transport[7]==1 && transport[8]==0
                && transport[15]==1.25f && transport[22]==1, "Transport override");
        for (var entry : Map.of("light-samples", "17", "filter-radius", "NaN", "manifold", "yes",
                "water-dispersion", "1", "volumes", "disabled").entrySet())
            reject(() -> Headless.transport(path, new HashMap<>(Map.of(entry.getKey(), entry.getValue()))));
        path.adaptive = true;
        reject(() -> Headless.transport(path, new HashMap<>(Map.of("light-samples", "2"))));
        for (String text : new String[]{".04,1,1", ".04,1,1,", ".04,NaN,1,0", "-1,0,1,0", "1,0,0,0", "0,0,1,.99"})
            reject(() -> Headless.media(OfflineSettings.photo(), new HashMap<>(Map.of("height-fog", text))));
        for (String text : new String[]{"Infinity", "-1", "10.01"})
            reject(() -> Headless.media(OfflineSettings.photo(), new HashMap<>(Map.of("water-turbidity", text))));
    }

    static void precipitation() throws IOException {
        float[] film = new float[3*4*2];
        Arrays.fill(film, 1);
        var white = new FilmImage(4,2,3,film);
        float[] layer = {0,0,0,0, 2,-1,1,1};
        var particles = new FilmImage(2,1,4,layer);
        var blended = white.withUpscaledWeather(particles);
        for (int y=0; y<2; y++) for (int x=0; x<4; x++) {
            float t = new float[]{0,.25f,.75f,1}[x];
            int i = 3*(y*4+x);
            check(blended.pixels()[i] == 1+t && blended.pixels()[i+1] == 1-2*t
                    && blended.pixels()[i+2] == 1, "Premultiplied interpolation");
        }
        var dir = Files.createTempDirectory(Path.of("."), "film-");
        var aov = dir.resolve("frame-00002.aov");
        var f = new FilmFrame(2,1,1,new float[6],new float[6],new float[6],null,0,0,null,null);
        check(f.compositeWeather(aov, film, 4, 2) == film, "Missing companion");
        ExrWriter.writeRgba(dir.resolve("frame-00002-weather.exr"),2,1,FloatBuffer.wrap(layer));
        check(Arrays.equals(f.compositeWeather(aov, film, 4, 2), blended.pixels()), "Companion mismatch");
        for (float v : film) check(v == 1, "Changed history");
    }

    private static void livePreview(Path dir) throws Exception {
        // Odd sensor dimensions exposed a missing top row and right column.
        int w = 961, h = 543;
        FloatBuffer sum = FloatBuffer.allocate(w * h * 4);
        for (int i = 0; i < w * h; i++) {
            float weight = 1 + i % 7;
            sum.put(i % w == w - 1 ? weight : 0).put(.25f * weight)
                    .put(i / w == h - 1 ? weight : 0).put(weight);
        }
        sum.flip();
        FilmPreview film = FilmPreview.from(sum.asReadOnlyBuffer(), w, h, 1, false, null);
        int pw = film.width(), ph = film.height();
        check(pw == 478 && ph == 270, "Preview aspect");
        double r = 0, b = 0;
        for (int i = 0; i < pw * ph; i++) {
            r += film.rgb()[3 * i];
            check(film.rgb()[3 * i + 1] == .25f, "Variable sample weight");
            b += film.rgb()[3 * i + 2];
        }
        check(Math.abs(r * w / (pw * ph) - 1) < 1e-6 && Math.abs(b * h / (pw * ph) - 1) < 1e-6,
                "Missing preview edge");
        var screen = film.screen(39);
        check(screen.version() == 39 && (screen.abgr()[0] & 255) == 0 &&
                (screen.abgr()[0] & 0xff0000) != 0, "ABGR orientation");
        film.publish(dir);
        var png = ImageIO.read(dir.resolve("preview.png").toFile());
        check(png.getWidth() == pw && png.getHeight() == ph, "PNG size");
        for (int i = 0; i < pw * ph; i++) {
            int c = screen.abgr()[i];
            int argb = (c & 0xff00ff00) | (c & 255) << 16 | (c >> 16 & 255);
            check(argb == png.getRGB(i % pw, i / pw), "Screen and PNG disagree");
        }
        FilmPreview.from(FloatBuffer.wrap(new float[]{1,0,0,1}), 1, 1, 1, false, null).publish(dir);
        check(ImageIO.read(dir.resolve("preview.png").toFile()).getWidth() == 1, "Replaced preview");
    }

    private static void detail() throws Exception {
        check(FilmDetail.parse("17,3,79,51", 96, 54).equals(new FilmDetail(17, 3, 79, 51)), "Valid edge crop");
        check(java.util.Arrays.equals(FilmDetail.steps("1,9", 23), new int[]{1, 9, 23}), "Cumulative detail output");
        check(java.util.Arrays.equals(FilmDetail.steps(null, 1), new int[]{1}), "No intermediate output");
        for (String text : new String[]{"0,0,0,1", "95,0,2,20", "1,2,3", "1,2,3,4,", "0,53,1,2", "-1,0,1,1", "1,1,1,2147483647"})
            reject(() -> FilmDetail.parse(text, 96, 54));
        for (String text : new String[]{"0", "1,1", "4,3", "1,23", "1,", "", "1.5"})
            reject(() -> FilmDetail.steps(text, 23));
    }

    public static void main(String[] args) throws Exception {
        detail();
        media();
        precipitation();
        float[] rgb = new float[3*N], layer = new float[4*N];
        for (int i = 0; i < N; i++) {
            rgb[3*i] = (i%W-10)*.075f;
            rgb[3*i+1] = .2f + i*.01f;
            rgb[3*i+2] = 7f/(1+i/W);
            layer[4*i+1] = (i%7)*.03f;
            layer[4*i+3] = i/(float)N;
        }
        Path dir = Files.createTempDirectory(Path.of("."), "film-");
        try {
            var s = scene();
            livePreview(dir);
            layout(dir,rgb,layer,s);
            if (Boolean.getBoolean("develop")) process(dir,rgb,layer,s);
        } finally {
            try (var files = Files.list(dir)) {
                for (var p : files.toList()) Files.delete(p);
            }
            Files.delete(dir);
        }
        System.out.println("PASS linear film, weather, view, protected output");
    }
}
