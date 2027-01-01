package dev.spectralgi;

import dev.spectralgi.api.Lens;
import dev.spectralgi.api.Shutter;
import dev.spectralgi.api.SpectralIntegrator;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** One sequential movie worker. Every output frame may sample several
 * scene times, but only the guide pose carries history to the next frame. */
final class CinemaTake {
    private final RenderQueue.Job job;
    private final OfflineSettings settings;
    private final ShotPlayback playback;
    private final CinemaPlan plan;
    private final FocusTrack focus;
    private final int width, height, frames;
    private final Shutter shutter;
    private final CinemaOutput output;
    private final StringBuilder optics = new StringBuilder("# frame seconds focus_blocks focal_mm\n");
    private View previous;
    private boolean warm, cancelled;
    private BooleanSupplier requested;

    private boolean stopped() {
        if (!cancelled) cancelled = Thread.currentThread().isInterrupted() || requested.getAsBoolean();
        return cancelled;
    }

    CinemaTake(RenderQueue.Job job, OfflineSettings settings, ShotPlayback playback, CinemaPlan plan,
               FocusTrack focus, int width, int height, int frames, CinemaOutput output) {
        this.job = job;
        this.settings = settings;
        this.playback = playback;
        this.plan = plan;
        this.focus = focus;
        this.width = width;
        this.height = height;
        this.frames = frames;
        this.output = output;
        shutter = plan.shutter();
        if (plan.interpolate()) playback.interpolate();
    }

    private record View(FrameStream.View frame, Lens lens, int medium) {
        float[] relativeTo(double x, double z) {
            float[] previous = frame.camera().clone();
            previous[0] += (float)(frame.originX() - x);
            previous[2] += (float)(frame.originZ() - z);
            return previous;
        }
    }

    private View at(int f, int index) throws IOException {
        double seconds = shutter.seconds(f,frames,settings.fps,index);
        var view = playback.advance(seconds, (float)width/height, true,
                c -> NativeBridge.offlineSection(c.x(),c.y(),c.z(),c.quads(),c.count()));
        float[] camera = view.camera();
        Lens lens = focus.active() ? settings.lens.focusAt(focus.distance((float)seconds)) : settings.lens;
        if (index == shutter.guide() && lens.enabled() && f >= plan.first())
            optics.append(f).append(' ').append((float)seconds).append(' ').append(lens.focus()).append(' ')
                    .append(lens.focalLength(camera[12],camera[13])).append('\n');
        NativeBridge.offlineOrigin(view.originX(),view.originZ());
        int medium = playback.probeInFrame() ? NativeBridge.PROBE_CAMERA
                : playback.medium(camera, NativeBridge.offlineMediumAt(camera[0],camera[1],camera[2]));
        return new View(view,lens,medium);
    }

    private static final int STREAM_MASK = 0xffffff;

    // A warm frame starts at iteration zero with proposals or tile
    // decisions trained by earlier frames. Do not replay those samples.
    // Slices and resumes use exactly the same stream as a complete take.
    static int exposureSeed(OfflineSettings s, Shutter shutter, int base, int frame, int k) {
        return s.freshCinemaStreams() ? shutter.exposureSeed(base,frame,k) : shutter.seed(base,k);
    }

    static int historyMode(OfflineSettings s, Shutter shutter, boolean warm, int frame, int k) {
        if (!warm || s.external() || !s.adaptive) return 0;
        // The native seed travels in one float. Reset all retained
        // training before its 24-bit stream counter wraps, even mid-frame.
        if (s.freshCinemaStreams() && ((frame*shutter.samples()+k) & STREAM_MASK) == 0) return 0;
        return k == 0 && frame%24 == 0 ? 2 : 1;
    }

    void render(CinemaIndex index, BooleanSupplier stop) throws IOException {
        requested = stop;
        if (stopped()) return;
        int end = plan.limit(frames);
        playback.base.uploadOffline();
        // A slice or resume needs the same preceding guide camera and
        // accumulated geometry as a complete take.
        for (int f = Math.max(0,plan.first()-1); f < end && !stopped(); f++) {
            String name = CinemaIndex.stem(f);
            double progress = (f+1-plan.first())/(double)(end-plan.first());
            if (f < plan.first() || index.complete(name)) {
                output.gap();
                warm = false;
                previous = at(f,shutter.guide());
                job.progress = progress;
                continue;
            }
            job.frame(f,plan.first(),end);
            float[] jitter = jitter(f);
            var film = shutter.active() ? new ShutterFilm(shutter) : null;
            View guide = null;
            CinemaOutput.Sample exposed = null;
            int baseSeed = settings.seed;
            for (int k = 0; k < shutter.samples(); k++) {
                if (stopped()) return;
                job.stratum(k,shutter.samples());
                var view = at(f,k);
                settings.lens = view.lens();
                settings.seed = exposureSeed(settings,shutter,baseSeed,f,k);
                var sample = renderTime(f,k,view,jitter);
                if (stopped()) return;
                if (k == shutter.guide()) {
                    int medium = NativeBridge.frameMedium(true);
                    view.frame().camera()[19] = (medium & 255) == 3 ? 1 : 0;
                    guide = new View(view.frame(),view.lens(),medium);
                }
                if (film != null) film.add(sample);
                else exposed = sample;
            }
            if (film != null) exposed = film.finish();
            settings.lens = guide.lens();
            settings.seed = baseSeed;
            if (stopped()) return;
            output.write(name,exposed,settings,guide.frame().camera(),guide.medium(),guide.frame().exposure(),jitter);
            previous = guide;
            job.progress = progress;
        }
        if (!stopped()) output.finish(settings,frames,optics,playback.weather.active());
    }

    private static float[] jitter(int frame) {
        if (!(Cinema.RR_SCALE > 0)) return null;
        int phases = Math.max(8,(int)Math.ceil(8 * Cinema.RR_SCALE * Cinema.RR_SCALE));
        return new float[]{Cinema.halton(frame%phases+1,2),Cinema.halton(frame%phases+1,3)};
    }

    private CinemaOutput.Sample renderTime(int f, int k, View view, float[] jitter) throws IOException {
        double ox = view.frame().originX(), oz = view.frame().originZ();
        float[] camera = view.frame().camera();
        float[] prev = previous == null ? null : previous.relativeTo(ox,oz);
        float previousFocus = previous == null ? view.lens().focus() : previous.lens().focus();
        // Preserve trained guides. Re-evaluate tile decisions once every
        // 24 output frames, including after a cold start or a resume gap.
        NativeBridge.offlineWarmAdaptive(historyMode(settings,shutter,warm,f,k));
        warm = !settings.external() && settings.adaptive;
        float dx = jitter == null ? 0 : jitter[0]-.5f, dy = jitter == null ? 0 : jitter[1]-.5f;
        NativeBridge.offlineFilm(dx,dy,jitter != null);
        float[] nativeSettings = settings.toNative(view.medium(),previousFocus);
        if (shutter.active()) {
            double begin = shutter.boundary(f,frames,settings.fps,k);
            double end = shutter.boundary(f,frames,settings.fps,k+1);
            nativeSettings = playback.exposure(camera,begin,end).apply(nativeSettings);
        }
        boolean specular = jitter != null && plan.aov();
        if (settings.external()) {
            var info = new SpectralIntegrator.Frame(width,height,settings.seed,settings.filterRadius,view.lens(),
                    f,frames,settings.fps,dx,dy,shutter,k);
            return extension(info,nativeSettings,camera,prev,ox,oz,specular,k == shutter.guide());
        }
        NativeBridge.offlineBegin(width,height,settings.withBudget(nativeSettings),camera,prev,true);
        camera[19] = (NativeBridge.frameMedium(true) & 255) == 3 ? 1 : 0;
        var acc = RenderQueue.progressive(job,width,height,settings,this::stopped);
        if (acc == null) return null;
        return new CinemaOutput.Sample(acc,WeatherLayer.capture(width,height,camera,null),
                StarGuide.capture(width,height,camera),specular ? CinemaOutput.specularMeans(width,height) : null,
                k == shutter.guide() ? WaterPath.capture(width,height,camera,null) : null);
    }

    // The queue owns the scene and the provider owns its estimator. Between
    // frames, the host can update just the changed sections and atlas patches.
    private CinemaOutput.Sample extension(SpectralIntegrator.Frame frame, float[] nativeSettings,
            float[] camera, float[] previous, double originX, double originZ, boolean specular, boolean guide) throws IOException {
        int w = frame.width(), h = frame.height();
        boolean motion = settings.denoiser == OfflineSettings.Denoiser.OPTIX_TEMPORAL || plan.aov();
        java.nio.FloatBuffer weather;
        float[] water;
        var cp = RenderCheckpoint.start(settings, w, h, "cinema");
        RenderQueue.Accumulation image;
        // Ray queries need no device film unless the host also computes flow.
        try (var rays = NativeBridge.offlineRayFrame(motion ? w : 1, motion ? h : 1,
                nativeSettings, camera, previous, originX, originZ)) {
            image = RenderQueue.integrate(job, settings, cp, rays, frame, this::stopped);
            if (image == null) return null;
            // The device film can be 1x1. Query the shutter layer at the actual output size.
            weather = WeatherLayer.capture(w, h, rays.camera(), rays);
            water = guide ? WaterPath.capture(w, h, rays.camera(), rays) : null;
        }
        if (motion) {
            // The same primary motion and depth as native non-PT estimators.
            // Preserve every colour and denoising sample supplied by the extension.
            NativeBridge.offlineAov();
            NativeBridge.offlineRead(null, null, null, null, cp.motion);
            cp.motion.asFloatBuffer().get(image.motion());
        }
        return new CinemaOutput.Sample(image,weather,null,specular ? CinemaOutput.specularMeans(w,h) : null,water);
    }
}
