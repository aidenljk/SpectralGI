package dev.spectralgi;

import dev.spectralgi.CinemaIndex.Plane;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Path;

/** Writes only the requested planes. The temporal history never contains precipitation or display effects. */
final class CinemaOutput {
    record Sample(RenderQueue.Accumulation image, FloatBuffer weather, StarGuide stars, float[] specular, float[] water) {
        Sample(RenderQueue.Accumulation image, FloatBuffer weather, StarGuide stars, float[] specular) {
            this(image, weather, stars, specular, null);
        }
    }

    private final int w, h;
    private final Path out;
    private final CinemaPlan plan;
    private final CinemaIndex index;
    private final FilmPost post;
    private float[] previousDenoised;
    private FilmSpace previousSpace;
    private boolean previousSeparated;
    private String report;

    CinemaOutput(int w, int h, Path out, CinemaPlan plan, CinemaIndex index, FilmPost post) {
        this.w = w;
        this.h = h;
        this.out = out;
        this.plan = plan;
        this.index = index;
        this.post = post;
    }

    void gap() {
        previousDenoised = null;
        previousSpace = null;
    }

    void write(String name, Sample sample, OfflineSettings settings, float[] camera,
               int medium, float exposure, float[] jitter) throws IOException {
        var image = sample.image();
        Path film = out.resolve(name + ".exr");
        if (plan.exr()) ExrWriter.write(film, w, h, image.beauty());
        StarGuide stars = sample.stars();
        if (stars != null && (plan.exr() || plan.aov())) stars.write(film, image.beauty());
        float[] normal = plan.aov() || settings.denoiser != OfflineSettings.Denoiser.NONE
                ? NativeDenoise.cameraSpace(image.normal(), camera) : null;
        float[] shown = switch (settings.denoiser) {
            case OPTIX_TEMPORAL -> temporal(image, normal, camera, stars);
            case OIDN -> RenderQueue.denoise(w, h, image.beauty(), image.albedo(), normal, camera, stars);
            case NONE -> image.beauty();
        };
        if (plan.exr() && !plan.png() && settings.denoiser != OfflineSettings.Denoiser.NONE)
            ExrWriter.write(out.resolve(name + "-denoised.exr"), w, h, shown);
        FloatBuffer weather = sample.weather();
        if (sample.water() != null && (plan.exr() || plan.aov()))
            ExrWriter.writeWaterPath(out.resolve(name + "-water-path.exr"), w, h, sample.water());
        if (weather != null) {
            if (plan.exr() || plan.aov()) ExrWriter.writeRgba(out.resolve(name + "-weather.exr"), w, h, weather);
            if (plan.exr() || plan.png()) shown = WeatherLayer.blend(weather, shown);
            if (plan.exr()) ExrWriter.write(out.resolve(name + "-composite.exr"), w, h, shown);
        }
        if (plan.exr() && settings.cinemaColorExr)
            ExrWriter.writeColor(out.resolve(name + "-color.exr"), w, h, shown, false);
        if (plan.png()) {
            float[] display = RenderQueue.displayLinear(shown, w, h, exposure, settings.look, camera, sample.water(),
                    Look.surfaces(w, h, settings.look, camera, image.albedo(), image.normal(), w, h),
                    Look.spread(settings,camera,w,h));
            RenderQueue.writePng(out.resolve(name + ".png"), w, h, display, 1f);
            if (post.enabled())
                post.write(out.resolve(name + "-post.png"), w, h, display, RenderQueue.depthOf(image, w, h, true), camera);
        }
        // Following reconstruction workers watch for the AOV rename. Its
        // weather and stellar companions have to be visible before that point.
        if (plan.aov()) {
            new FilmFrame(w, h, exposure, image.beauty(), image.albedo(), normal, image.motion(),
                    jitter == null ? .5f : jitter[0], jitter == null ? .5f : jitter[1],
                    camera, sample.specular()).write(out.resolve(name + ".aov"));
        }
        report = FilmOutput.manifest(camera, medium, image, w, h, settings, post, "frame-NNNNN-post.png");
        int planes = 0;
        if (plan.exr() && !plan.png() && settings.denoiser != OfflineSettings.Denoiser.NONE)
            planes |= Plane.DENOISED.bit();
        if (weather != null && plan.exr()) planes |= Plane.COMPOSITE.bit();
        if (plan.exr() || plan.aov()) {
            if (weather != null) planes |= Plane.WEATHER.bit();
            if (sample.water() != null) planes |= Plane.WATER_PATH.bit();
            if (stars != null) planes |= Plane.STARS.bit();
        }
        index.publish(name, planes);
    }

    private float[] temporal(RenderQueue.Accumulation image, float[] normal, float[] camera, StarGuide stars) {
        var space = FilmSpace.temporal(camera, image.beauty(), w, h, previousSpace);
        var layer = stars == null || space == FilmSpace.SENSOR ? null : stars.project(image.albedo(), image.normal());
        boolean history = space == previousSpace && previousSeparated == (layer != null);
        previousDenoised = NativeDenoise.temporal(w, h, image.beauty(), image.albedo(), normal, image.motion(),
                history ? previousDenoised : null, space, layer);
        previousSpace = space;
        previousSeparated = layer != null;
        if (layer == null) return previousDenoised;
        float[] result = previousDenoised.clone();
        layer.restore(result);
        return result;
    }

    void finish(OfflineSettings settings, int count, StringBuilder optics, boolean weather) throws IOException {
        Path details = out.resolve("render.txt");
        // A complete resume must preserve the original integrator and sampling statistics.
        if (report == null && java.nio.file.Files.isRegularFile(details)) return;
        var manifest = new StringBuilder(report == null ? "estimator=" + settings.estimator() + "\n" : report);
        if (settings.lens.enabled()) {
            CinemaIndex.text(out.resolve("optics.txt"), optics.toString());
            manifest.append("frame_optics=optics.txt\n");
        }
        if (weather) manifest.append("frame_weather=weather.txt\n");
        manifest.append("shutter_degrees=").append(plan.shutter().angle())
                .append("\ntime_samples=").append(plan.shutter().samples())
                .append("\ninterpolate=").append(plan.interpolate()).append('\n');
        if (plan.shutter().active()) {
            manifest.append("time_guide_sample=").append(plan.shutter().guide()).append('\n');
            manifest.append("time_integral=equal strata, sampling budget per time, work totals per frame\n");
        }
        manifest.append("frames=").append(count).append("\nfps=").append(settings.fps)
                .append("\nfirst_frame=").append(plan.first()).append("\nend_frame=").append(plan.limit(count)).append('\n');
        if (plan.exr()) manifest.append("frames_raw=frame-NNNNN.exr\n");
        if (plan.exr() && settings.cinemaColorExr)
            manifest.append("frames_color=frame-NNNNN-color.exr\n")
                    .append("color.source=after denoising and weather, before exposure\n")
                    .append("color.transform=nonnegative linear Rec.709, neutral axis, Y<=0 to black\n");
        if (plan.aov()) manifest.append("frames_aov=frame-NNNNN.aov\n");
        if (plan.exr() || plan.aov()) manifest.append("precipitation_when_active=frame-NNNNN-weather.exr\n");
        if (plan.exr() || plan.aov()) manifest.append("water_path_when_active=frame-NNNNN-water-path.exr\n");
        if (plan.exr()) manifest.append("composite_when_active=frame-NNNNN-composite.exr\n");
        if (plan.png() || plan.exr()) {
            String shown = plan.png() ? ".png" : settings.denoiser == OfflineSettings.Denoiser.NONE ? ".exr" : "-denoised.exr";
            manifest.append("frames_shown=frame-NNNNN").append(shown).append(" (").append(settings.denoiser).append(")\n");
        }
        CinemaIndex.text(details, manifest.toString());
    }

    /** Means of the specular AOV (r, g, b, roughness per pixel) of the frame just rendered (GPU sums / sample counts). */
    static float[] specularMeans(int w, int h) {
        int n = w * h;
        java.nio.ByteBuffer spec = RenderQueue.direct(w, h);
        java.nio.ByteBuffer alb = RenderQueue.direct(w, h);
        NativeBridge.offlineReadSpecular(spec);
        NativeBridge.offlineRead(null, null, alb, null, null);
        java.nio.FloatBuffer s = spec.asFloatBuffer(), a = alb.asFloatBuffer();
        float[] out = new float[4 * n];
        for (int i = 0; i < n; ++i) {
            float count = a.get(4 * i + 3);
            if (count > 0) for (int c = 0; c < 4; ++c) out[4 * i + c] = s.get(4 * i + c) / count;
            else out[4 * i + 3] = 1f;
        }
        return out;
    }
}
