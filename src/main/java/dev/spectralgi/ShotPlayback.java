package dev.spectralgi;

import dev.spectralgi.api.CameraTrack;
import dev.spectralgi.api.WeatherTrack;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

/** Camera, environment, texture and mesh timeline shared by live and cinema playback. */
final class ShotPlayback implements AutoCloseable {
    final SceneSnapshot base;
    final CameraTrack poses;
    final WeatherTrack weather;
    final FrameStream.Summary summary;
    private final FrameStream frames;
    private final List<Cinema.TimedPatch> textures;
    private final EntityAtlas.Upload uploads = new EntityAtlas.Upload();
    private int applied;
    private FrameMotion motion;
    private double previousTime = -1;

    void interpolate() {
        if (previousTime >= 0) throw new IllegalStateException("Select interpolation before playback");
        if (summary.frames() > 1) motion = new FrameMotion(base);
    }

    ShotPlayback(Path dir, SceneSnapshot base, SceneEdits.CameraEdit edit,
                 Path poseFile, Path weatherFile) throws IOException {
        this.base = base;
        poses = Files.notExists(poseFile) ? CameraTrack.EMPTY : CameraTrack.load(poseFile);
        weather = Files.notExists(weatherFile) ? WeatherTrack.parse("", base.camera)
                : WeatherTrack.load(weatherFile, base.camera);
        textures = Cinema.readTextures(dir,base);
        summary = FrameStream.inspect(dir,edit);
        frames = new FrameStream(dir,edit);
    }

    int length(int fps, double focusDuration) throws IOException {
        // One pose holds the view through the recording. A still may be
        // animated by an independent focus pull or weather track.
        double duration = poses.keys().size() >= 2 ? poses.duration() : Math.max(summary.duration(),poses.duration());
        if (summary.frames() == 0 && poses.keys().size() < 2)
            duration = Math.max(duration,Math.max(focusDuration,weather.duration()));
        if (!(fps > 0 && fps <= 1000 && duration >= 0 && duration*fps < Integer.MAX_VALUE-1))
            throw new IOException("Invalid recording duration or frame rate");
        // A float timestamp can land just below an integral frame even
        // though the writer stored the exact last frame at this FPS.
        double last = duration*fps;
        double nearest = Math.rint(last);
        if ((double)(float)(nearest/fps) == duration) last = nearest;
        return (int)Math.floor(last+1e-5) + 1;
    }

    FrameStream.View advance(double seconds, float aspect, boolean offline,
                             Consumer<SceneSnapshot.Section> sink) throws IOException {
        if (!(seconds >= previousTime && seconds >= 0 && Double.isFinite(seconds)))
            throw new IllegalArgumentException("Expected non-decreasing playback time");
        previousTime = seconds;
        var view = motion == null ? frames.advance((float)seconds,sink) : motion.sample(frames,seconds,sink);
        while (applied < textures.size() && textures.get(applied).time() <= (motion == null ? seconds + 1e-4 : (float)seconds)) {
            var patch = textures.get(applied++).patch();
            uploads.send(patch,base.atlasUvRows,offline);
        }
        double ox = view == null ? base.originX : view.originX();
        double oz = view == null ? base.originZ : view.originZ();
        float[] camera = weather.apply(seconds,view == null ? base.camera : view.camera());
        if (poses.active()) poses.at(seconds).apply(camera,ox,oz);
        camera[13] = aspect;
        return new FrameStream.View(camera,ox,oz,view == null ? base.exposure : view.exposure());
    }

    /** The analytic streak and spray kernels integrate only the part of
     * the simulation left inside this stratum. Preserve the camera shutter
     * when an instantaneous shot or a step replay has no moving clock. */
    record WeatherExposure(float duration, float residual) {
        static final WeatherExposure RECORDED = new WeatherExposure(-1,0);

        float[] apply(float[] settings) {
            if (duration < 0) return settings;
            float[] out = java.util.Arrays.copyOf(settings,36);
            out[34] = duration;
            out[35] = residual;
            return out;
        }
    }

    WeatherExposure exposure(float[] camera, double begin, double end) throws IOException {
        if (camera[18] < 0 || WeatherLayer.features(camera) == 0)
            return WeatherExposure.RECORDED;
        double clock, duration;
        if (weather.active()) {
            double elapsed = weather.elapsed(previousTime);
            clock = (Math.max(0,base.camera[18]) + elapsed % 86400.) % 86400.;
            duration = Math.max(0, weather.elapsed(end) - weather.elapsed(begin));
        } else if (motion != null) {
            // In a recording use the local rate of the same key interval
            // used to interpolate the camera. Never advance the decoder.
            var a = frames.currentView();
            var b = a == null ? null : frames.preview();
            if (b == null || b.time() <= frames.currentTime() ||
                    a.camera()[18] < 0 || b.view().camera()[18] < 0)
                return new WeatherExposure(0,0);
            double dt = (double)b.time() - frames.currentTime();
            double span = FrameMotion.clockDelta(a.camera()[18], b.view().camera()[18]);
            double u = Math.clamp((previousTime - frames.currentTime()) / dt, 0, 1);
            clock = a.camera()[18] + span*u;
            duration = Math.abs(span)*(end-begin)/dt;
        } else return WeatherExposure.RECORDED;
        // At 86,400 seconds the camera float advances in 7.8 ms steps.
        // Send the missing fraction separately to the host. An exact key
        // can differ from its original double time after float rounding.
        double residual = Math.IEEEremainder(clock - camera[18],86400.);
        return new WeatherExposure((float)Math.min(.05,duration),
                Math.abs(residual) <= .005 ? (float)residual : 0);
    }

    /** Exact keys retain the game's air/water classification. A free camera
     * or a sub-frame crossing needs the water surface at its own time. */
    boolean probeInFrame() { return poses.active() || (motion != null && motion.mediumTransition()); }

    int medium(float[] camera, int found) {
        int medium = found;
        if (!poses.active()) {
            boolean water = (found & 255) == 3;
            if (camera[19] > .5f) medium = water ? found : (base.cameraMedium & 255) == 3 ? base.cameraMedium : 3;
            else if (water) medium = 0;
        }
        camera[19] = (medium & 255) == 3 ? 1 : 0;
        return medium;
    }

    @Override public void close() throws IOException { frames.close(); }
}
