package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.Lens;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.SpectralIntegrator;
import dev.spectralgi.api.Shutter;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/** Real provider, changing geometry, two clocks, temporal guides and an interrupted take. */
public final class CinemaIntegratorTest implements SpectralIntegrator {
    private int opens, closes, tiles;
    private boolean cancel, fail;
    private RayScene last;

    @Override public String id() { return "probe:movie"; }
    @Override public String revision() { return "2"; }
    @Override public boolean supportsLens() { return true; }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static void closed(RayScene scene) {
        if (scene == null) return;
        try {
            scene.wavelengths();
            throw new AssertionError("Borrowed scene survived session close");
        } catch (IllegalStateException expected) { }
    }

    @Override public Session open(RayScene scene, Frame frame) {
        closed(last);
        last = scene;
        ++opens;
        int n = frame.frameIndex();
        double seconds = frame.seconds();
        check(frame.cinema() && frame.fps() == 2 && frame.frameCount() == 3 && frame.frameSeconds() == n * .5, "timing");
        check(frame.seed() == frame.shutter().seed(127, frame.timeSample()) && frame.lens().enabled(), "lens and seed");
        if (frame.shutter().active()) {
            check(n == 1 && frame.shutter().samples() == 3, "sub-frame number");
            check(Math.abs(seconds - (.5 + (frame.timeSample()-1)/12.)) < 1e-9, "sub-frame time");
            double power = .5 + seconds*seconds*(3-2*seconds)/6;
            check(Math.abs(frame.lens().focus() - 1/power) < .0001, "sub-frame focus");
        } else check(seconds == n * .5, "instantaneous shutter");
        check(scene.originX() == 16 && scene.originZ() == 0, "origin");
        float[] camera = scene.camera();
        check(Math.abs(camera[18] - (7 + 10 * seconds)) < 1e-5 && scene.eye().y() == 2, "clock");
        camera[1] = -1;
        check(scene.eye().y() == 2, "mutable view");
        check(Math.abs(Environment.from(camera).cloudDisplacementX() - 30 * seconds) < .0001, "wind");
        var rays = new RayBatch(1);
        scene.primary(rays, scene.direction(.5f, .5f), 551, 7, 0);
        scene.trace(rays);
        var hit = rays.get(0);
        check(hit.event() == RayBatch.Event.SURFACE && Math.abs(hit.position().y() - Math.floor(seconds*2) * .25f) < 1e-5,
                "replayed section in frame " + n + " at " + hit.position());
        check(scene.wavelengths() != null, "wavelengths");
        try {
            NativeBridge.offlineReset();
            throw new AssertionError("Changed frame during an active session");
        } catch (IllegalStateException expected) { }
        return new Session() {
            @Override public void render(Tile tile) throws IOException {
                if (fail) throw new IOException("test failure");
                ++tiles;
                for (int i = 0; i < tile.size(); ++i) {
                    tile.rgb()[3*i] = frame.shutter().active()
                            ? (float)(seconds*seconds) + tile.pass() : n + tile.pass();
                    tile.rgb()[3*i+1] = .25f;
                    tile.rgb()[3*i+2] = -.05f;
                    tile.guides(i, new RayBatch.Vec3(.7f,.2f,.4f), new RayBatch.Vec3(0,1,0), 99);
                }
            }

            @Override public void close() {
                check(scene.wavelengths() != null, "scene released before provider");
                ++closes;
            }
        };
    }

    static SceneSnapshot.Section floor(float y) {
        var data = ByteBuffer.allocateDirect(100).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 4; ++i) data.putFloat(i < 2 ? -16 : 16).putFloat(y)
                .putFloat(i == 0 || i == 3 ? -16 : 16).putFloat(.5f).putFloat(.5f).putInt(-1);
        return new SceneSnapshot.Section(1, 0, 0, 1, data.putInt(0).flip());
    }

    static void recording(Path dir) throws IOException {
        Files.createDirectories(dir);
        var scene = new SceneSnapshot();
        scene.originX = 16;
        scene.width = 48;
        scene.height = 32;
        scene.atlasW = scene.atlasH = 1;
        scene.atlas = ByteBuffer.allocateDirect(4).putInt(0, -1);
        float[] c = scene.camera;
        c[1] = 2;
        c[4] = c[11] = -1;
        c[6] = c[15] = c[17] = c[27] = 1;
        c[12] = .5f;
        c[13] = 1.5f;
        c[18] = 7;
        c[23] = 40;
        scene.sections.add(floor(0));
        scene.camera = Environment.from(c).cloudDisplacement(0, 0).snapshot();
        scene.save(dir.resolve("base.sgscene"));
        Files.writeString(dir.resolve("weather.txt"), "0 0 3 0\n1 10 3 0\n");
        Files.writeString(dir.resolve("focus.txt"), "0 2\n1 1.5\n");
        try (var out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(dir.resolve("frames.bin.gz"))))) {
            out.writeInt(0xffc05347);
            for (int f = 0; f < 3; ++f) {
                out.writeFloat(.5f * f);
                out.writeInt(scene.camera.length);
                for (float x : scene.camera) out.writeFloat(x);
                out.writeDouble(16);
                out.writeDouble(0);
                out.writeFloat(1);
                out.writeInt(1);
                SceneSnapshot.writeSection(new RenderIO(), out, floor(f * .25f));
            }
        }
    }

    private static void postPublication(RenderQueue.Job job, CinemaIntegratorTest provider) throws Exception {
        job.id += "-look";
        Path out = job.output(), png = out.resolve("frame-00001-post.png");
        var plan = new CinemaPlan(0, 3, false, true, true, true, null, null, null);
        var pack = SceneEdits.CameraEdit.IDENTITY;
        String original = job.settings.shaderPack;
        job.settings.shaderPack = OfflineSettings.PACK_REALTIME;
        int[] selected = {0}, processed = {0};
        try {
            RenderQueue.postHook = request -> {
                check(request.equals(OfflineSettings.PACK_REALTIME), "unresolved pack lost");
                ++selected[0];
                return new FilmPost("weather", "revision-one", (w,h,rgb,depth,camera) -> {
                    if (processed[0]++ == 0) return null;
                    int frame = Math.round((camera[18]-7)/5);
                    check(Math.abs(depth[(h/2)*w+w/2]-(2-.25f*frame)) < .01, "post depth");
                    int[] pixels = new int[w*h];
                    Arrays.fill(pixels, 0x123450+frame);
                    return pixels;
                });
            };
            try {
                Cinema.render(job, () -> false, pack, plan);
                throw new AssertionError("Published incomplete post-processing");
            } catch (IOException expected) {
                check(expected.getMessage().contains("Incomplete post-process"), expected.toString());
            }
            check(Files.readAllLines(out.resolve("frames.index")).size() == 1 &&
                    Files.notExists(out.resolve("frame-00000.aov")) && Files.notExists(out.resolve("render.txt")),
                    "published frame or notified follower before post");
            Cinema.render(job, () -> false, pack, plan);
            check(selected[0] == 2 && processed[0] == 4, "post selector must run once per take");
            check((javax.imageio.ImageIO.read(png.toFile()).getRGB(0,0)&0xffffff)==0x123451, "wrong post frame");
            String manifest = Files.readString(out.resolve("render.txt"));
            check(manifest.contains("png_shader_pack=weather (frame-NNNNN-post.png)") &&
                    manifest.contains("png_shader_key=revision-one"), "look omitted from render report");
            int opens = provider.opens;
            byte[] valid = Files.readAllBytes(png), broken = valid.clone();
            broken[broken.length/2] ^= 1;
            Files.write(png, broken);
            Cinema.render(job, () -> false, pack, plan);
            check(provider.opens == opens+1 && Arrays.equals(valid,Files.readAllBytes(png)), "repair one styled frame");
            Files.delete(png);
            Cinema.render(job, () -> false, pack, plan);
            check(provider.opens == opens+2 && Arrays.equals(valid,Files.readAllBytes(png)), "missing styled frame");
            RenderQueue.postHook = request -> new FilmPost("weather", "revision-two", (w,h,rgb,depth,camera) -> null);
            try {
                Cinema.render(job, () -> false, pack, plan);
                throw new AssertionError("Mixed shader revisions");
            } catch (IOException expected) { check(expected.getMessage().contains("settings"), expected.toString()); }
            check(provider.opens == opens+2 && provider.closes == provider.opens, "unexpected estimator work");
        } finally {
            RenderQueue.postHook = null;
            job.settings.shaderPack = original;
        }
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("spectralgi.cinemaAov", "true");
        System.setProperty("spectralgi.cinemaResume", "true");
        var provider = new CinemaIntegratorTest();
        IntegratorProviders.register("probe", provider);
        var job = new RenderQueue.Job();
        job.type = "cinema";
        job.id = "probe-" + System.nanoTime();
        job.scene = Path.of(job.id);
        recording(job.scene);
        job.settings = OfflineSettings.cinema();
        job.settings.fps = 2;
        job.settings.samples = 2;
        job.settings.seed = 127;
        job.settings.provider = provider.id();
        job.settings.lens = new Lens(2, 2, 36, 5, 12, 1);
        Path archive = job.scene.resolveSibling(job.id + ".sgjob");
        RenderQueue.exportJob(job, archive);
        job = RenderQueue.importJob(archive);
        check(job.settings.provider.equals(provider.id()) && Files.exists(job.scene.resolve("weather.txt")), "import");
        Path out = job.output();
        NativeBridge.loadOffline();
        try {
            provider.fail = true;
            try {
                Cinema.render(job, () -> false);
                throw new AssertionError("Ignored provider failure");
            } catch (IOException good) { check("test failure".equals(good.getMessage()), good.toString()); }
            closed(provider.last);
            provider.fail = false;
            Cinema.render(job, () -> provider.cancel |= provider.opens == 2);
            check(!Files.exists(out.resolve("frame-00000.exr")), "published an interrupted frame");
            Cinema.render(job, () -> false);
            closed(provider.last);
            for (int f = 0; f < 3; ++f) {
                String stem = String.format(Locale.ROOT, "frame-%05d", f);
                var film = FilmFrame.read(out.resolve(stem + ".aov"));
                check(film.camera()[18] == 7 + f * 5, "AOV clock");
                check(film.beauty()[0] == f + .5f && film.beauty()[2] == -.05f, "signed moments");
                check(Arrays.equals(film.beauty(), FilmImage.rgb(out.resolve(stem + ".exr")).pixels()), "linear EXR");
                check(film.albedo()[0] == .7f, "provider guides");
                float z = film.motion()[4 * (16 * 48 + 24) + 2];
                check(Math.abs(z - (2 - .25f * f)) < .01, "native depth " + z);
                check(film.jittered() == (Cinema.RR_SCALE > 0), "RR flag");
                check(Files.isRegularFile(out.resolve(stem + ".png")), "display");
            }
            check(Files.readString(out.resolve("render.txt")).contains(provider.id()), "missing provider");
            String report = Files.readString(out.resolve("render.txt"));
            check(report.contains("revision=2"), "revision");
            Cinema.render(job, () -> false);
            check(Files.readString(out.resolve("render.txt")).equals(report), "empty resume changed report");
            check(provider.opens == 5 && provider.closes == 5, "session count " + provider.opens);
            Path damaged = out.resolve("frame-00001.aov");
            Path unrelated = out.resolve("frame-00001-post.png");
            Path foreign = out.resolve("frame-00001-denoised.exr");
            Files.write(unrelated, new byte[4]);
            Files.write(foreign, new byte[8]);
            Files.write(damaged, new byte[8]);
            Cinema.render(job, () -> false);
            check(provider.opens == 6 && provider.closes == 6
                    && FilmFrame.read(damaged).beauty()[0] == 1.5f, "repair one missing guide");
            Files.write(unrelated, new byte[12]);
            Files.delete(foreign);
            Cinema.render(job, () -> false);
            check(provider.opens == 6, "unrequested files must not invalidate the take");
            byte[] valid = Files.readAllBytes(damaged);
            byte[] broken = valid.clone();
            broken[broken.length/2] ^= 4;
            Files.write(damaged, broken);
            try (var held = CinemaIndex.lock(out)) {
                try { CinemaIndex.lock(out).close(); throw new AssertionError("Two writers in the same take"); }
                catch (IOException good) { check(good.getMessage().contains("already writing"), good.toString()); }
            }
            Cinema.render(job, () -> false);
            check(provider.opens == 7 && provider.closes == 7 && java.util.Arrays.equals(Files.readAllBytes(damaged),valid),
                    "missed same-size damaged frame");
            job.settings.seed++;
            try {
                Cinema.render(job, () -> false);
                throw new AssertionError("Mixed seeds on resume");
            } catch (IOException expected) { check(expected.getMessage().contains("settings"), expected.toString()); }
            job.settings.seed--;
            var pack = SceneEdits.CameraEdit.IDENTITY;
            job.id += "-proof";
            var proof = new CinemaPlan(1, 2, false, true, false, true, null, null, null);
            Cinema.render(job, () -> false, pack, proof);
            check(Files.isRegularFile(job.output().resolve("frame-00001.png")), "missing selected frame");
            check(!Files.exists(job.output().resolve("frame-00000.png")) &&
                  !Files.exists(job.output().resolve("frame-00002.png")) &&
                  !Files.exists(job.output().resolve("frame-00001.aov")) &&
                  !Files.exists(job.output().resolve("frame-00001.exr")), "range or storage mode");
            var rest = new CinemaPlan(0, 3, false, true, false, true, null, null, null);
            Cinema.render(job, () -> false, pack, rest);
            check(provider.opens == 10 && provider.closes == 10, "overlapping range");
            check(Files.exists(job.output().resolve("frame-00000.png")) &&
                  Files.exists(job.output().resolve("frame-00002.png")), "complete range");
            String earlier = job.id;
            job.id += "-time";
            var shutter = new CinemaPlan(1,2,true,true,true,true,null,null,null,new Shutter(180,3),true);
            Cinema.render(job, () -> provider.opens >= 12, pack, shutter);
            check(provider.opens == 12 && !Files.exists(job.output().resolve("frame-00001.aov")),
                    "partial exposure published");
            Cinema.render(job, () -> false, pack, shutter);
            var exposure = FilmFrame.read(job.output().resolve("frame-00001.aov"));
            check(Math.abs(exposure.beauty()[0]-(.75+1./216)) < 1e-6, "shutter integral");
            check(exposure.beauty()[2] == -.05f && exposure.camera()[18] == 12, "shutter guides");
            check(exposure.jittered() == (Cinema.RR_SCALE > 0), "shutter RR flag");
            check(Files.readString(job.output().resolve("render.txt")).contains("samples_per_pixel=6"), "time pass count");
            check(Arrays.equals(exposure.beauty(), FilmImage.rgb(job.output().resolve("frame-00001.exr")).pixels()),
                    "shutter linear film");
            Cinema.render(job, () -> false, pack, shutter);
            check(provider.opens == 15 && provider.closes == 15, "time resume");
            try {
                var changed = new CinemaPlan(1,2,true,true,true,true,null,null,null,new Shutter(90,3),true);
                Cinema.render(job, () -> false, pack, changed);
                throw new AssertionError("Shutter change on resume");
            } catch (IOException expected) { check(expected.getMessage().contains("settings"), expected.toString()); }
            // One brief cancellation pulse in tile 2 of a four-tile pass.
            // Nothing from this exposure may reach the denoiser, index or disk.
            job.id += "-cancel";
            job.settings.samples = 100_000;
            job.settings.width = 384;
            job.settings.height = 257;
            int start = provider.tiles;
            boolean[] requested = {false};
            Cinema.render(job, () -> {
                if (requested[0]) throw new AssertionError("Cancellation not latched");
                return requested[0] = provider.tiles >= start+2;
            }, pack, shutter);
            check(requested[0] && provider.tiles == start+2 && provider.closes == 16,
                    "late cancellation at " + (provider.tiles-start));
            check(job.samples == 0 && job.progress < 1 && !Files.exists(job.output().resolve("render.txt")) &&
                    Files.readAllLines(job.output().resolve("frames.index")).size() == 1, "partial exposure indexed");
            try (var frames = Files.newDirectoryStream(job.output(), "frame-*")) {
                check(!frames.iterator().hasNext(), "wrote a partial frame");
            }
            closed(provider.last);
            job.settings.width = job.settings.height = 0;
            job.settings.samples = 2;
            postPublication(job, provider);
            job.id = earlier;
            Files.writeString(job.scene.resolve("weather.txt"), "0 0 0 0\n");
            try {
                Cinema.render(job, () -> false);
                throw new AssertionError("Mixed weather on resume");
            } catch (IOException expected) { check(expected.getMessage().contains("Weather"), expected.toString()); }
        } finally {
            NativeBridge.offlineClose();
        }
        System.out.println("PASS cinema integrator, replay, signed film, motion, lifetime and post receipts");
    }
}
