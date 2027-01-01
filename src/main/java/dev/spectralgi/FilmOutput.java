package dev.spectralgi;

import dev.spectralgi.api.CameraTrack;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayScene;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import static dev.spectralgi.RenderQueue.*;

/** Publish stills and describe the actual estimator used for stills and movies. */
final class FilmOutput {
    private FilmOutput() {}

    static void writePhoto(Job job, SceneSnapshot source, float[] camera, int medium, Accumulation acc, int w, int h,
                           OfflineSettings s, RayScene rays, FilmPost post, boolean keepFilm) throws IOException {
        Path dir = job.output();
        Files.createDirectories(dir);
        boolean exr = s.exr || !s.png; // Older jobs could disable both switches.
        Path film = dir.resolve("beauty.exr");
        StarGuide stars = rays == null ? StarGuide.capture(w, h, camera) : null;
        if (exr) {
            ExrWriter.write(film, w, h, acc.beauty());
            if (stars != null) stars.write(film, acc.beauty());
            ExrWriter.write(dir.resolve("albedo.exr"), w, h, acc.albedo());
            ExrWriter.write(dir.resolve("normal.exr"), w, h, acc.normal());
        }
        // view depth of the first surface (blocks, 0 = sky) as a grey image: compositing, and shader packs' post-processing
        float[] depth = exr || post.enabled() ? depthOf(acc, w, h, post.enabled()) : null;
        if (exr && depth != null) {
            float[] grey = new float[3 * w * h];
            for (int i = 0; i < w * h; ++i) grey[3 * i] = grey[3 * i + 1] = grey[3 * i + 2] = depth[i];
            ExrWriter.write(dir.resolve("depth.exr"), w, h, grey);
        }
        float[] shown = acc.beauty();
        // a still has no previous frame: the temporal denoiser (cinema) means the single-frame one here (it used to be
        // accepted and silently skipped)
        if (s.denoiser != OfflineSettings.Denoiser.NONE) {
            float[] guide = NativeDenoise.cameraSpace(acc.normal(), camera);
            float[] out = denoise(w, h, acc.beauty(), acc.albedo(), guide, camera, stars);
            if (exr) ExrWriter.write(dir.resolve("denoised.exr"), w, h, out);
            shown = out;
        }
        float[] clean = shown;
        shown = WeatherLayer.develop(exr ? dir : null, "", w, h, camera, clean, rays);
        if (exr && s.colorExr) ExrWriter.writeColor(dir.resolve("color.exr"), w, h, shown, false);
        float[] water = WaterPath.capture(w, h, camera, rays);
        if (exr && water != null) ExrWriter.writeWaterPath(dir.resolve("water-path.exr"), w, h, water);
        if (s.png) {
            float[] display = displayLinear(shown, w, h, job.exposure, s.look, camera, water,
                    Look.surfaces(w, h, s.look, camera, acc.albedo(), acc.normal(), w, h), Look.spread(s,camera,w,h));
            writePng(dir.resolve("final.png"), w, h, display, 1f);
            post.write(dir.resolve("final-post.png"), w, h, display, depth, camera);
        }
        var info = new StringBuilder(manifest(camera, medium, acc, w, h, s, post, "final-post.png"));
        describeCapture(info, source, camera);
        if (keepFilm) sizes(info, dir, "checkpoint.bin");
        if (exr) {
            info.append("raw=beauty.exr\n");
            if (s.colorExr) {
                String parent = shown != clean ? "composite.exr" : clean == acc.beauty() ? "beauty.exr" : "denoised.exr";
                info.append("color=color.exr\ncolor.source=").append(parent)
                    .append("\ncolor.transform=nonnegative linear Rec.709, neutral axis, Y<=0 to black, no exposure\n");
                sizes(info, dir, "color.exr");
            }
            sizes(info, dir, "beauty.exr", "albedo.exr", "normal.exr");
            if (depth != null) sizes(info, dir, "depth.exr");
            if (water != null) sizes(info, dir, "water-path.exr");
            if (stars != null) sizes(info, dir, "beauty.sgstars");
            if (s.denoiser != OfflineSettings.Denoiser.NONE) sizes(info, dir, "denoised.exr");
            if (shown != clean) {
                info.append("precipitation=premultiplied linear weather.exr over clean film, composite.exr\n");
                sizes(info, dir, "weather.exr", "composite.exr");
            }
        }
        if (s.png) {
            info.append("display=final.png\nexposure=").append(job.exposure).append('\n');
            sizes(info, dir, "final.png");
            if (post.enabled()) sizes(info, dir, "final-post.png");
        }
        byte[] report = info.toString().getBytes(StandardCharsets.UTF_8);
        RenderIO.replace(dir.resolve("render.txt"), false, out -> out.write(report));
        job.retirePreview();
    }

    // List only the layers written by this take. An interrupted job may
    // have left older optional layers in its in-game output directory.
    private static void sizes(StringBuilder out, Path dir, String... names) throws IOException {
        for (var name : names) {
            long bytes = Files.size(dir.resolve(name));
            if (bytes == 0) throw new IOException("Empty film layer " + name);
            out.append("bytes.").append(name).append('=').append(bytes).append('\n');
        }
    }

    private static void describeCapture(StringBuilder out, SceneSnapshot source, float[] camera) {
        out.append("estimator_revision=").append(RenderCheckpoint.ESTIMATOR).append('\n');
        out.append("scene_key=").append(source.filmKey()).append('\n');
        try {
            var pose = CameraTrack.Key.fromCamera(0, camera, source.originX, source.originZ);
            out.append("camera_key=").append(pose.line()).append('\n');
        } catch (IllegalArgumentException nonstandardBasis) {
            // A legacy capture or a synthetic probe can lack a perspective basis.
        }
        out.append("sun=").append(camera[14]).append(',').append(camera[15]).append(',')
           .append(camera[16]).append(',').append(camera[17]).append(',').append(camera[24]).append('\n');
        out.append("moon_phase=").append(Environment.moonPhase(camera)).append('\n');
        out.append("moon_diameter_degrees=").append(Environment.moonDiameter(camera)).append('\n');
        out.append("environment_flags=").append(camera.length > 32 ? (int)camera[32] : 0).append('\n');
    }

    static String manifest(float[] camera, int medium, Accumulation acc, int w, int h,
                           OfflineSettings s, FilmPost post, String postFile) {
        boolean pt = !s.adaptive && (s.integrator == OfflineSettings.Integrator.PATH || s.integrator == OfflineSettings.Integrator.BRANCHED);
        boolean cameraOnly = s.adaptive && !s.external() && acc.gpu() && NativeBridge.offlineCameraAdaptive();
        boolean merging = s.adaptive ? !cameraOnly && s.usesAdaptiveMerging() : s.integrator == OfflineSettings.Integrator.VCM || s.integrator == OfflineSettings.Integrator.PPM
                || s.integrator == OfflineSettings.Integrator.SPPM;
        Object integratorName = cameraOnly ? "ADAPTIVE (guided camera paths)" :
                s.adaptive ? "ADAPTIVE (" + (merging ? "consistent: guided PT / BPT / VCM" : "unbiased: guided PT / BPT") + ")" : s.integrator;
        StringBuilder b = new StringBuilder();
        java.util.function.BiConsumer<String, Object> put = (k, v) -> b.append(k).append('=').append(v).append('\n');
        put.accept("estimator", cameraOnly ? "unbiased (relative to the scene model)" : s.estimator());
        put.accept("integrator", s.external() ? s.provider : integratorName);
        put.accept("seed", s.seed);
        if (camera[12]>0 && Float.isFinite(camera[12])) {
            var disc=new dev.spectralgi.api.AngularDisc(Environment.moonDiameter(camera));
            put.accept("moon_solid_angle_sr",disc.solidAngle());
            put.accept("moon_center_diameter_px",disc.diameterPixels(h,camera[12]));
            put.accept("moon_center_area_px2",disc.areaPixels(h,camera[12],0));
        }
        // The embedded .sgi program is independent of the optional GLSL
        // display pack. Name the stages after all overlays have been applied.
        var program = GraphicsProgram.embedded(camera);
        put.accept("graphics_stages", program.isEmpty() ? "none" : program.stages().stream()
                .sorted().map(GraphicsProgram.Stage::id).collect(Collectors.joining(",")));
        if (!program.isEmpty()) put.accept("graphics_sha256", program.fingerprint());
        put.accept("lens", s.lens.enabled() ? "thin" : "pinhole");
        if (s.lens.enabled()) {
            put.accept("focus_blocks", s.lens.focus());
            put.accept("f_number", s.lens.fNumber());
            put.accept("sensor_width_mm", s.lens.sensorWidth());
            put.accept("aperture_blades", s.lens.blades());
            put.accept("blade_angle_degrees", s.lens.bladeAngle());
            put.accept("aperture_squeeze", s.lens.squeeze());
        }
        if (s.external()) {
            put.accept("revision", IntegratorProviders.require(s.provider).revision());
            put.accept("device", "Java with GPU ray queries");
            put.accept("samples_per_pixel", acc.samples());
            put.accept("seconds", String.format(java.util.Locale.ROOT, "%.1f", acc.seconds()));
            put.accept("resolution", w + "x" + h);
            put.accept("filter_radius_requested", s.filterRadius);
            put.accept("camera_medium", String.format("0x%08x", medium));
            put.accept("dispersion", s.dispersion + (s.waterDispersion ? " (+water)" : ""));
            put.accept("volumes", s.volumes);
        } else {
            if (s.adaptive) {
                String a = NativeBridge.offlineAdaptive();
                put.accept("adaptive", a == null || a.isEmpty() ? "no GPU iterations" : a);
                put.accept("adaptive_water",s.adaptiveWater);
                put.accept("adaptive_canopy",s.adaptiveCanopy);
                if (s.adaptiveForce != 0) put.accept("adaptive_force", s.adaptiveForce);
                if (acc.gpu() && !cameraOnly) put.accept("adaptive_shared_packet", merging ? "shifted base-2 radical inverse" : "fresh per paired BPT light path");
                put.accept("adaptive_rules", cameraOnly ?
                        "guided path tracing without a light pass or merging, no measuring iterations, fixed-count guarantees do not cover time or error stops" :
                        "per 16x16 tile per iteration one technique set (guided path tracing with k samples, or guided"
                        + " bidirectional: VCM, or connections + light tracing when unbiased), fixed from finished iterations only; MIS over the"
                        + " pixel's own set; consistent setting: path-traced pixels hand the paths whose last non-delta vertex is followed by"
                        + " specular events and a small light to photon estimators of the shared light pass (merging; connections and light"
                        + " tracing of medium photons with MIS, or a camera beam in water), a partition by that vertex; guides frozen during an iteration, defensive"
                        + " BSDF mixture >= 0.5 with a uniform floor; measuring iterations stay out of the image; equal weight per image iteration"
                        + " after averaging the tile's samples; fixed-count guarantees do not cover time or error stops");
            }
            put.accept("devices_requested", s.devices);
            put.accept("gpu_used", acc.gpu());
            put.accept("cpu_used", acc.cpu());
            put.accept(pt ? "gpu_samples_per_pixel" : "gpu_iterations", acc.gpu() ? acc.samples() : 0);
            put.accept(pt ? "cpu_samples_per_pixel" : "cpu_iterations", acc.cpuPasses());
            put.accept("seconds", String.format(java.util.Locale.ROOT, "%.1f", acc.seconds()));
            put.accept("resolution", w + "x" + h);
            put.accept("strict", s.adaptive || s.strict);
            put.accept("max_depth", s.adaptive || s.strict || s.maxDepth == 0 ? "none (Russian roulette)" : s.maxDepth);
            put.accept("roulette_from_depth", s.rrDepth);
            put.accept("pixel_filter", s.filterRadius > .5f ? "gaussian radius " + s.filterRadius + " (all integrators)" : "box");
            put.accept("camera_medium", String.format("0x%08x", medium));
            put.accept("dispersion", s.dispersion + (s.waterDispersion ? " (+water)" : ""));
            put.accept("volumes", s.volumes);
            put.accept("manifold_sampling", pt ? s.manifold : "not used by " + integratorName);
            put.accept("light_samples", pt ? s.lightSamples : "not used by " + integratorName);
            put.accept("branching", !s.adaptive && s.integrator == OfflineSettings.Integrator.BRANCHED ? s.bsdfSplits + " splits to depth " + s.splitDepth : "off");
            put.accept("radiance_clamp", pt && !s.strict && s.clampRadiance > 0 ? s.clampRadiance : "off");
            if (merging) put.accept("merge_radius", s.mergeRadius + " shrinking with alpha " + s.mergeAlpha);
            if (!s.adaptive && s.integrator == OfflineSettings.Integrator.MLT) put.accept("large_step", s.largeStep);
        }
        put.accept("error_threshold", s.noiseThreshold > 0 ? s.stopMetric + " <= " + s.noiseThreshold : "off");
        put.accept("noise_definition", "max of the 95th and 1/4 of the 99.5th percentile of the per-pixel relative standard error, all channels");
        if (acc.noise() >= 0) put.accept("noise_reached", String.format(java.util.Locale.ROOT, "%.4f", acc.noise()));
        if (acc.statistics() != null) {
            var stats = acc.statistics();
            put.accept("error_pixels", stats.estimatedPixels() + "/" + (w * h));
            put.accept("error_invalid_pixels", stats.invalidPixels());
            if (!stats.complete()) put.accept("error_estimates", "unavailable");
        }
        if (acc.statistics() != null && acc.statistics().complete()) {
            Metrics m = acc.statistics().metrics();
            put.accept("relmse_estimated", String.format(java.util.Locale.ROOT, "%.4g", m.relMse()));
            put.accept("mape_estimated", String.format(java.util.Locale.ROOT, "%.4f", m.mape()));
            put.accept("rmse_estimated_relative", String.format(java.util.Locale.ROOT, "%.4f", m.rmse()));
            put.accept("error_estimates", "from the estimator's own per-pixel variance (no reference image): expected error against the exact"
                    + " image for unbiased estimators; consistent ones (merging) exclude the merging bias. relMSE = mean V/(mean^2+floor^2),"
                    + " MAPE = mean sqrt(2/pi) sqrt(V)/max(mean,floor), RMSE = sqrt(mean V)/image average, floor = 2% of the image average");
        }
        if (!s.external()) {
            int[] o = NativeBridge.offlineOverflow();
            put.accept("subsampled", (o[0] | o[2] | o[3]) == 0 ? "none"
                    : "light_vertices>16:" + Integer.toUnsignedLong(o[0]) + " mlt_splats>31:" + Integer.toUnsignedLong(o[2])
                      + " vcm_copy>16:" + Integer.toUnsignedLong(o[3]) + " (weighted uniform reservoir)");
            put.accept("photon_map_replays", Integer.toUnsignedString(o[1]));
        }
        put.accept("model", "estimates are with respect to the scene model (RGB textures upsampled to reflectance spectra,"
                + " procedural water waves, atmosphere: haze sphere 96 / fog sphere 512 blocks around the camera,"
                + " water beyond the snapshot up to its bounding sphere)");
        put.accept("denoiser", s.denoiser);
        if (!s.png) return b.toString();
        put.accept("png_display", Environment.hasPerceptualDisplay(camera) ? "Oklab hue" : "per-channel");
        put.accept("png_light_look", s.look ? "on (bloom / night look, display only)" : "off");
        put.accept("png_shader_pack", post.enabled() ? post.name() + " (" + postFile + ")" : "none");
        if (post.enabled()) put.accept("png_shader_key", post.key());
        return b.toString();
    }

    // CinemaUpscale also consumes older .aov files with no camera program.
}
