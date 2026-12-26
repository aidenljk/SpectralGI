package dev.spectralgi;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/** A full-resolution window into a path film. Restrict primary samples only, never ray transport. */
record FilmDetail(int left, int top, int width, int height) {
    static FilmDetail parse(String crop, int w, int h) {
        String[] parts = crop.split(",", -1);
        if (parts.length != 4) throw new IllegalArgumentException("Expected --crop left,top,width,height");
        int x = Headless.integer(parts[0], 0, w - 1);
        int y = Headless.integer(parts[1], 0, h - 1);
        return new FilmDetail(x, y, Headless.integer(parts[2], 1, w - x), Headless.integer(parts[3], 1, h - y));
    }

    static int[] steps(String text, int samples) {
        String[] parts = text == null ? new String[0] : text.split(",", -1);
        if (parts.length > 32) throw new IllegalArgumentException("At most 32 intermediate outputs");
        int[] targets = new int[parts.length + 1];
        for (int i = 0; i < parts.length; i++)
            targets[i] = Headless.integer(parts[i], i == 0 ? 1 : targets[i - 1] + 1, samples - 1);
        targets[parts.length] = samples;
        return targets;
    }

    static void render(Path source, Path out, Map<String, String> options) throws IOException {
        if (!options.containsKey("size")) throw new IllegalArgumentException("Specify the full --size WxH");
        options.putIfAbsent("integrator", "path");
        String mode = options.get("integrator");
        if (!(mode.equals("path") || mode.equals("branched"))
                || !options.getOrDefault("device", "gpu").equals("gpu"))
            throw new IllegalArgumentException("Detail supports GPU path and branched only");
        options.putIfAbsent("denoiser", "none");
        options.putIfAbsent("samples", "128");
        OfflineSettings s = Headless.renderJob(source, "detail", options, false).settings;
        if (s.denoiser != OfflineSettings.Denoiser.NONE || s.look)
            throw new IllegalArgumentException("Detail uses clean film before full-frame development");
        if (s.samples > 16_777_216) throw new IllegalArgumentException("Too many detail samples for a float film");
        FilmDetail crop = parse(Headless.take(options, "crop", ""), s.width, s.height);
        int[] targets = steps(options.remove("milestones"), s.samples);
        String exposure = Headless.take(options, "exposure", "captured");
        if (exposure.equals("auto")) throw new IllegalArgumentException("Use --exposure captured or a multiplier");
        SceneEdits edits = SceneEdits.take(options);
        Headless.done(options);
        if (Files.exists(out)) throw new IOException("Choose a fresh detail directory " + out);
        SceneSnapshot scene = SceneSnapshot.load(source);
        edits.apply(scene);
        if (!exposure.equals("captured")) scene.exposure = LivePreview.exposure(exposure, scene.exposure);
        scene.camera[13] = (float) s.width / s.height;
        NativeBridge.loadOffline();
        try {
            scene.uploadOffline();
            NativeBridge.offlineBegin(s.width, s.height, s.toNative(scene.cameraMedium), scene.camera, null, true);
            Files.createDirectories(out.getParent());
            Files.createDirectory(out);
            crop.trace(s, scene.exposure, targets, out);
            System.out.println(out);
        } finally {
            NativeBridge.offlineClose();
        }
    }

    private void trace(OfflineSettings s, float exposure, int[] targets, Path out) throws IOException {
        ByteBuffer sum = RenderQueue.direct(width, height), sq = RenderQueue.direct(width, height);
        int previous = 0;
        double ms = 0;
        for (int target : targets) {
            ms += NativeBridge.offlineDetail(target - previous, left, s.height - top - height, width, height, sum, sq);
            Path dest = target == s.samples ? out : Files.createDirectory(out.resolve("spp-" + target));
            save(dest, s, exposure, target, ms, sum.asFloatBuffer(), sq.asFloatBuffer());
            previous = target;
        }
    }

    private void save(Path out, OfflineSettings s, float exposure, int samples, double ms,
                      FloatBuffer sum, FloatBuffer sq) throws IOException {
        int count = width * height;
        float[] rgb = RenderQueue.mean(sum, count);
        for (int p = 0; p < count; p++)
            if (sum.get(p * 4 + 3) != samples || sq.get(p * 4 + 3) != samples)
                throw new IOException("Unexpected sample count at pixel " + p);
        ExrWriter.write(out.resolve("beauty.exr"), width, height, rgb);
        RenderQueue.writePng(out.resolve("preview.png"), width, height, rgb, exposure);
        if (samples > 1) {
            for (int p = 0; p < count; p++) for (int c = 0; c < 3; c++) {
                double mu = sum.get(4 * p + c) / (double) samples;
                double moment = sq.get(4 * p + c) / (double) samples;
                rgb[3 * p + c] = (float) Math.sqrt(Math.max(0, moment - mu * mu) / (samples - 1));
            }
            ExrWriter.write(out.resolve("stderr.exr"), width, height, rgb);
        }
        var stats = FilmStatistics.measure(sum, sq, count);
        String info = String.format(Locale.ROOT,
                "full=%dx%d%ncrop=%d,%d,%d,%d%nintegrator=%s%nseed=%d%nsamples=%d%nexposure=%s%ngpuMs=%.3f%n"
                + "error_pixels=%d/%d%nerror_invalid_pixels=%d%n",
                s.width, s.height, left, top, width, height, s.integrator, s.seed, samples, exposure, ms,
                stats.estimatedPixels(), count, stats.invalidPixels());
        String mse = "unavailable";
        if (stats.complete()) {
            var m = stats.metrics();
            info += String.format(Locale.ROOT, "noise=%.8g%nrelMse=%.8g%nmape=%.8g%nrmse=%.8g%n",
                    m.noise(), m.relMse(), m.mape(), m.rmse());
            mse = String.format(Locale.ROOT, "%.6g", m.relMse());
        } else info += "error_estimates=unavailable" + System.lineSeparator();
        Files.writeString(out.resolve("render.txt"), info);
        System.out.printf(Locale.ROOT, "[SpectralGI] detail %d spp, %.1f ms, relative MSE %s%n", samples, ms, mse);
    }
}
