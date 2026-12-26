import dev.spectralgi.FilmImage;
import dev.spectralgi.Headless;
import dev.spectralgi.NativeBridge;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Supply a captured scene. Runs in a fresh scratch directory without Minecraft. */
public final class HeadlessFilmTest {
    static final Path renders = Path.of("spectralgi/renders");
    static final String film = renders.resolve("prefix/checkpoint.bin").toString();
    static String scene, eye;
    static final boolean LENS=Boolean.getBoolean("lens");
    static String focus="1.86", stop="1.4", extra=null;
    static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
    static void run(String id, int budget, String pack, String... options) throws IOException {
        render("photo", id, budget, pack, options);
    }
    static void render(String mode, String id, int budget, String pack, String... options) throws IOException {
        var args = new ArrayList<>(List.of(mode, scene, id, "--size", "96x54", "--seed", "714",
                "--samples", Integer.toString(budget), "--integrator", System.getProperty("provider", "path"), "--denoiser", "none",
                "--device", System.getProperty("device", "gpu"), "--pack", pack));
        if (LENS) args.addAll(List.of("--f-stop", stop, "--focus", focus, "--sensor-width", "70",
                "--blades", "7", "--blade-angle", "25", "--squeeze", ".8"));
        if(extra!=null) args.addAll(List.of("--height-fog", extra));
        if (eye != null) args.addAll(List.of("--camera-medium", eye));
        args.addAll(List.of(options));
        Headless.main(args.toArray(String[]::new));
    }
    static void detail(String id, String pack, int left, int top, int w, int h) throws IOException {
        render("detail", id, 23, pack, "--crop", left + "," + top + "," + w + "," + h, "--milestones", "1,9");
        Path out = Path.of(id);
        check(!Files.exists(out.resolve("spp-1/stderr.exr")), "No error estimate at one sample");
        var first = Files.readAllLines(out.resolve("spp-1/render.txt"));
        check(first.contains("error_estimates=unavailable") && first.contains("error_pixels=0/" + (w*h))
                && first.stream().noneMatch(t -> t.startsWith("relMse=")), "No noise estimate at one sample");
        check(Files.exists(out.resolve("preview.png")) && Files.isRegularFile(out.resolve("render.txt")), "No detail preview");
        for (boolean prefix : List.of(true, false)) {
            Path take = prefix ? out.resolve("spp-9") : out;
            var report = Files.readAllLines(take.resolve("render.txt"));
            check(report.contains("error_pixels=" + (w*h) + "/" + (w*h)) && report.contains("error_invalid_pixels=0"),
                    "Detail moment coverage");
            var small = FilmImage.rgb(take.resolve("beauty.exr"));
            var error = FilmImage.rgb(take.resolve("stderr.exr"));
            var full = FilmImage.rgb(renders.resolve(prefix ? "prefix/beauty.exr" : "reference/beauty.exr"));
            check(small.width() == w && small.height() == h && error.width() == w && error.height() == h, "Detail dimensions");
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) for (int c = 0; c < 3; c++) {
                int i = (y * w + x) * 3 + c;
                int j = ((full.height() - top - h + y) * full.width() + left + x) * 3 + c;
                check(Float.floatToRawIntBits(small.pixels()[i]) == Float.floatToRawIntBits(full.pixels()[j]),
                        "Detail differs at " + x + "," + y + " channel " + c + " " + take);
                check(Float.isFinite(error.pixels()[i]) && error.pixels()[i] >= 0, "Invalid standard error");
            }
        }
    }
    static void reject(String id, int budget, String pack, String source) throws IOException {
        try { run(id, budget, pack, "--resume-from", source); }
        catch (IOException invalid) {
            check(!Files.exists(renders.resolve(id)), "Invalid input reserved an output directory");
            System.out.println("Rejected " + id + " (" + invalid.getMessage() + ")");
            return;
        }
        throw new AssertionError("Accepted " + id);
    }
    static void verifyReceipt(String take) throws IOException {
        Path root = renders.resolve(take);
        var report = Files.readAllLines(root.resolve("render.txt"));
        for (var field : List.of("scene_key=", "estimator_revision=", "sun=", "moon_phase=", "error_pixels=", "error_invalid_pixels="))
            check(report.stream().anyMatch(s -> s.startsWith(field)), "Missing " + field);
        for (var line : report) {
            if (!line.startsWith("bytes.")) continue;
            var pair = line.substring(6).split("=", 2);
            check(Long.parseLong(pair[1]) == Files.size(root.resolve(pair[0])), "Wrong layer size " + pair[0]);
        }
        try (var files = Files.list(root)) {
            for (Path path : files.toList()) {
                String name = path.getFileName().toString();
                if (name.endsWith(".exr") || name.endsWith(".png") || name.endsWith(".sgstars"))
                    check(report.contains("bytes." + name + "=" + Files.size(path)), "Unlisted file " + name);
            }
        }
    }
    static void compare(String name, boolean exact) throws IOException {
        Path ref = renders.resolve("reference/" + name + ".exr");
        Path branch = renders.resolve("branch/" + name + ".exr");
        if (name.equals("depth") && !Files.exists(ref)) {
            check(!Files.exists(branch), "Unexpected branch depth");
            return;
        }
        if (exact) {
            check(Files.mismatch(ref, branch) == -1, "Bytes differ for " + name);
            return;
        }
        // The CPU starts a new float accumulator before adding the prefix to its sum.
        // A different grouping of the same 23 samples need not give identical last bits.
        var a = ByteBuffer.wrap(Files.readAllBytes(ref)).order(ByteOrder.LITTLE_ENDIAN);
        var b = ByteBuffer.wrap(Files.readAllBytes(branch)).order(ByteOrder.LITTLE_ENDIAN);
        double sq = 0, den = 0;
        int stride = 96 * 12 + 8;
        check(a.limit() == b.limit(), "EXR size");
        for (int i = a.limit() - stride * 54; i < a.limit(); i += stride) {
            check(a.getInt(i + 4) == stride - 8, "scanline");
            for (int j = i + 8; j < i + stride; j += 4) {
                double x = a.getFloat(j), d = x - b.getFloat(j);
                sq += d*d; den += x*x;
            }
        }
        double rel = Math.sqrt(sq / Math.max(1.e-20, den));
        System.out.println(name + " relative L2 " + rel);
        check(rel < 5e-7, "Branch differs for " + name);
    }

    public static void main(String[] args) throws IOException {
        scene = args[0];
        String pack = "observer.sgi";
        if (Files.exists(renders) || Files.exists(Path.of(pack))) throw new IOException("Use a fresh test directory");
        Files.writeString(Path.of(pack), "spectralgi 1\nsensor = value * .35\npost = value * .94\n");
        try {
            Path signal = Files.createFile(Path.of("pause"));
            run("blocked", 9, pack, "--pause-file", signal.toString());
            check(!Files.exists(renders.resolve("blocked")), "Pre-paused run reserved output");
            Files.delete(signal);
            run("prefix", 9, pack, "--keep-film", "on", "--pause-file", signal.toString());
            byte[] saved = Files.readAllBytes(Path.of(film));
            verifyReceipt("prefix");
            check(Files.readAllLines(renders.resolve("prefix/render.txt")).contains("bytes.checkpoint.bin=" + saved.length),
                    "Missing retained checkpoint length");
            run("grade", 9, pack, "--resume-from", film, "--exposure", ".31");
            check(Files.mismatch(renders.resolve("prefix/beauty.exr"), renders.resolve("grade/beauty.exr")) == -1,
                    "Grading changed linear radiance");
            check(Files.readString(renders.resolve("grade/render.txt")).contains("exposure=0.31\n"),
                    "Missing display exposure");
            run("branch", 23, pack, "--resume-from", film);
            run("reference", 23, pack);
            run("control", 23, "none");
            verifyReceipt("branch");
            verifyReceipt("grade");
            var graded = Files.readAllLines(renders.resolve("grade/render.txt"));
            String key = graded.stream().filter(v -> v.matches("graphics_sha256=[0-9a-f]{64}")).findFirst().orElseThrow();
            check(Files.readAllLines(renders.resolve("branch/render.txt")).contains(key), "Exposure changed program key");
            check(graded.stream().noneMatch(v -> v.startsWith("bytes.checkpoint.bin=")), "Unexpected retained checkpoint");
            check(graded.stream().anyMatch(v -> v.startsWith("graphics_stages=") &&
                    v.contains("sensor") && v.contains("post")), "Missing graphics stages");
            var plain = Files.readString(renders.resolve("control/render.txt"));
            check(plain.contains("graphics_stages=none\n") && !plain.contains("graphics_sha256="), "Clear pack");
            check(Arrays.equals(saved, Files.readAllBytes(Path.of(film))), "Original film changed");
            Path ref = renders.resolve("reference/beauty.exr");
            boolean gpu = System.getProperty("device", "gpu").equals("gpu");
            for (String pass : List.of("beauty", "albedo", "normal", "depth")) compare(pass, gpu || pass.equals("depth"));
            if(gpu) check(Files.mismatch(renders.resolve("branch/final.png"),renders.resolve("reference/final.png"))==-1,
                    "Final PNG differs");
            if (gpu && List.of("path", "branched").contains(System.getProperty("provider", "path"))) {
                detail("window", pack, 7, 3, 43, 28);
                detail("edge", pack, 76, 0, 20, 12);
            }
            if(Boolean.getBoolean("weather")) {
                for(String layer:List.of("weather.exr","composite.exr"))
                    check(Files.mismatch(renders.resolve("branch/"+layer),renders.resolve("reference/"+layer))==-1,
                            "Weather layer differs "+layer);
            }
            check(Files.mismatch(ref, renders.resolve("control/beauty.exr")) != -1, "No pack effect");
            check(!Files.exists(renders.resolve("branch/checkpoint.bin")), "Unexpected checkpoint");
            extra=".035,67,6,.5";
            reject("changedMedium",23,pack,film);
            extra=null;
            eye = dev.spectralgi.SceneSnapshot.readView(Path.of(scene)).camera()[19] > .5f ? "air" : "water";
            reject("changedEye", 23, pack, film);
            eye = null;
            if (LENS) {
                focus="4.5";
                reject("wrongFocus", 23, pack, film);
                focus="1.86";
                stop="2.8";
                reject("wrongAperture", 23, pack, film);
                stop="1.4";
            }
            reject("wrongPack", 23, "none", film);
            reject("lowerBudget", 5, pack, film);
            Files.write(Path.of("truncated.bin"), Arrays.copyOf(saved, saved.length - 3));
            reject("truncated", 23, pack, "truncated.bin");
            System.out.println("PASS 9+14 vs 23 samples, verified linear EXRs, changed pack and bad films rejected");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
