package dev.spectralgi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Promo capture session (a throw-away game copy only): -Dspectralgi.qaPromo=<shots file> -Dspectralgi.qaDir=<dir>.
 * Shots file, one per line: name|time of day|commands run as op, ';'-separated|settle seconds  (a name starting with
 * "video" records a cinema base instead: ...|seconds of recording as a fifth field). Per shot: spectator mode, clear
 * weather, frozen time, the commands; once the traced scene is stable a vanilla screenshot (Spectral GI off: "RTX OFF"),
 * a real-time screenshot (on), and a scene snapshot <name>.sgscene (radius 16 chunks, 1280x720) in the capture
 * directory. An optional sixth field runs commands 0.8 seconds before the traced frame, useful for short events.
 * Supply 0 for a still in the fifth field. A seventh field "lightning" waits for the first traced stroke.
 * The screenshot and snapshot always use the same frame, even for a one-tick event. Then the game quits. Log lines "PROMO ...".
 */
final class PromoQa {
    private PromoQa() {}
    static final String FILE = System.getProperty("spectralgi.qaPromo", "");
    static final boolean ENABLED = !FILE.isEmpty();
    /** -Dspectralgi.qaPromoScout=true: real-time screenshots only (no RTX OFF shot, no snapshot) - to look for views. */
    static final boolean SCOUT = Boolean.getBoolean("spectralgi.qaPromoScout");
    private record Shot(String name, int time, String[] commands, int settleMs, int recordMs,
                        String[] events, boolean lightning, String[] recordingEvents) {}
    private static List<Shot> shots;
    private static int index, frame, state, lastCount = -1;
    private static long start, stableSince, phase;           // nanoTime: waits are in seconds (the game may run at 150 fps)
    private static double since(long t) { return (System.nanoTime() - t) * 1e-9; }
    private static Path dir;
    private static boolean triggered, backgroundSaved;
    private static final boolean CHECK_BACKGROUND = Boolean.getBoolean("spectralgi.qaBackground");

    private static void load() {
        shots = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(Path.of(FILE))) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] f = line.split("\\|");
                shots.add(new Shot(f[0].trim(), Integer.parseInt(f[1].trim()), f[2].split(";"), (int)(Float.parseFloat(f[3].trim()) * 1000),
                        f.length > 4 ? (int)(Float.parseFloat(f[4].trim()) * 1000) : 0,
                        f.length > 5 ? f[5].split(";") : new String[0],
                        f.length > 6 && "lightning".equals(f[6].trim()),
                        f.length > 7 ? f[7].split(";") : new String[0]));
            }
            dir = Path.of(System.getProperty("spectralgi.qaDir", "promo"));
            Files.createDirectories(dir);
        } catch (Exception e) { SpectralClient.LOG.error("PROMO: cannot read {}", FILE, e); shots = List.of(); }
        SpectralClient.LOG.info("PROMO: {} shots into {}", shots.size(), dir);
    }

    private static void command(MinecraftClient client, String cmd) {
        var server = client.getServer();
        if (server == null || client.player == null) return;
        var id = client.player.getUuid();
        server.execute(() -> {
            var player = server.getPlayerManager().getPlayer(id);
            if (player == null) return;
            server.getCommandManager().executeWithPrefix(player.getCommandSource().withLevel(4), cmd.trim());
        });
    }

    private static void screenshot(MinecraftClient client, String file) {
        try (NativeImage image = ScreenshotRecorder.takeScreenshot(client.getFramebuffer())) {
            image.writeTo(dir.resolve(file));
            SpectralClient.LOG.info("PROMO: screenshot {}", file);
        } catch (Exception e) { SpectralClient.LOG.warn("PROMO: screenshot {} failed", file, e); }
    }

    // Capture the inputs of the GL composite at the same instant as the
    // screenshot. The frame captured later for a photo may have new wind,
    // jitter and a different LOD, so replay alone cannot isolate seams.
    private static void captureLayer(int texture, String name) {
        if (texture == 0) return;
        int bound = glGetInteger(GL_TEXTURE_BINDING_2D);
        try (var transfer = new GlState.Pixels()) {
            glBindTexture(GL_TEXTURE_2D, texture);
            int w = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
            int h = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
            if (w <= 0 || h <= 0) return;
            try (NativeImage image = new NativeImage(w, h, false)) {
                image.loadFromTextureImage(0, false);
                image.mirrorVertically();
                image.writeTo(dir.resolve(name));
            }
        } catch (Exception e) {
            SpectralClient.LOG.warn("PROMO: failed to save {}", name, e);
        } finally {
            glBindTexture(GL_TEXTURE_2D, bound);
        }
    }

    // Read both depths before the composite overwrites the opaque depth.
    // The R/G channels are positive view distance in blocks (zero = sky).
    // B is premultiplied trace coverage, before the GL depth test.
    private static int lastDepth = -1;
    private static final boolean DEPTH = Boolean.getBoolean("spectralgi.qaDepth");

    static void depth(MinecraftClient client, Presenter presenter, org.joml.Matrix4f projection) {
        if (!DEPTH || state != 3 || lastDepth == index || shots == null || index >= shots.size()
                || shots.get(index).lightning() || since(phase) <= 5) return;
        var target = client.getFramebuffer();
        int w = target.textureWidth, h = target.textureHeight;
        int tw = presenter.tracedWidth(), th = presenter.tracedHeight();
        if (tw <= 0 || th <= 0 || presenter.tracedDepth() == 0) return;
        lastDepth = index;
        int bound = glGetInteger(GL_TEXTURE_BINDING_2D);
        try (var transfer = new GlState.Pixels()) {
            float[] z = new float[w*h], trace = new float[tw*th], rgb = new float[3*w*h];
            glBindTexture(GL_TEXTURE_2D, target.getDepthAttachment());
            glGetTexImage(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT, GL_FLOAT, z);
            glBindTexture(GL_TEXTURE_2D, presenter.tracedDepth());
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RED, GL_FLOAT, trace);
            glBindTexture(GL_TEXTURE_2D, presenter.tracedTexture());
            int[] rgba = new int[tw*th];
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8_REV, rgba);
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int i = y*w+x, j = (int)((y+.5)*th/h)*tw + (int)((x+.5)*tw/w);
                rgb[i*3] = z[i] >= 1 ? 0 : projection.m32() / (2*z[i]-1+projection.m22());
                rgb[i*3+1] = trace[j] >= 9999 ? 0 : trace[j];
                rgb[i*3+2] = (rgba[j] >>> 24) / 255.f;
            }
            Path file = dir.resolve(shots.get(index).name() + "-depth.exr");
            ExrWriter.write(file,w,h,rgb);
            SpectralClient.LOG.info("PROMO: depth {}",file);
        } catch (Exception e) {
            SpectralClient.LOG.warn("PROMO: depth readback failed", e);
        } finally {
            glBindTexture(GL_TEXTURE_2D,bound);
        }
    }

    /** Called from SpectralClient.render every frame (also while tracing is off). */
    static void frame(MinecraftClient client, Presenter presenter, boolean compiling) {
        if (shots == null) load();
        if (client.world == null || client.player == null) return;
        client.options.hudHidden = true;
        if (index >= shots.size()) { if (state != 99) { state = 99; SpectralClient.LOG.info("PROMO: done"); client.scheduleStop(); } return; }
        Shot s = shots.get(index);
        if (compiling && state != 0) {
            if (SpectralClient.tracing()) throw new AssertionError("Partial trace during shader compilation");
            if (state == 1) {
                if (CHECK_BACKGROUND && !backgroundSaved && since(start) >= 4 && client.currentScreen == null) {
                    screenshot(client, s.name() + "-loading.png");
                    backgroundSaved = true;
                }
                stableSince = System.nanoTime();
            } else if (state == 3) phase = System.nanoTime();
            return;
        }
        ++frame;
        switch (state) {
            case 0 -> {                    // set up the shot
                triggered = false;
                SpectralClient.setEnabled(true);
                for (String c : new String[]{"gamemode spectator", "weather clear 100000", "gamerule doDaylightCycle false",
                        "gamerule doWeatherCycle false", "time set " + s.time()}) command(client, c);
                for (String c : s.commands()) if (!c.isBlank()) command(client, c);
                frame = 0; lastCount = -1; start = stableSince = System.nanoTime(); state = 1;
                SpectralClient.LOG.info("PROMO: shot {} time {}", s.name(), s.time());
            }
            case 1 -> {                    // wait for the traced scene to settle (sections uploaded, count stable)
                int count = Scene.count();
                if (count != lastCount || Scene.pending()) { lastCount = count; stableSince = System.nanoTime(); }
                if ((since(start) * 1000 >= s.settleMs() && since(stableSince) > 2.0) || since(start) * 1000 > s.settleMs() + 30000) { state = 2; frame = 0; phase = System.nanoTime(); }
            }
            case 2 -> {                    // vanilla ("RTX OFF")
                if (SCOUT) { state = 3; frame = 0; phase = System.nanoTime(); return; }
                if (frame == 1) SpectralClient.setEnabled(false);
                if (frame > 3 && since(phase) > 1.5) { screenshot(client, s.name() + "-off.png"); SpectralClient.setEnabled(true); state = 3; frame = 0; phase = System.nanoTime(); }
            }
            case 3 -> {                    // real time, after the history converged
                if (!triggered && since(phase) >= 4.2) {
                    triggered = true;
                    for (String event : s.events()) if (!event.isBlank()) command(client, event);
                }
                float[] lens = SpectralClient.lastLens();
                boolean struck = triggered && lens != null && lens.length > 61 && lens[61] > 0;
                if (s.lightning() && since(phase) > 12 && !struck) {
                    SpectralClient.LOG.error("PROMO: timed out waiting for lightning in {}", s.name());
                    state = 99;
                    client.scheduleStop();
                    return;
                }
                if (s.lightning() ? struck : since(phase) > 5.0) {
                    if (!SpectralClient.tracing() || SpectralClient.lastLens() == null) {
                        if (since(phase) < 12) return;
                        SpectralClient.LOG.error("PROMO: {} failed, renderer inactive. No traced frame saved.", s.name());
                        state = 99;
                        client.scheduleStop();
                        return;
                    }
                    if (DEPTH && !s.lightning() && lastDepth != index && since(phase) < 6) return;
                    SpectralClient.LOG.info("PROMO: stats {} sections {} quads {} gpu {} ms exposure {}", s.name(), Scene.count(), Scene.quads(),
                            String.format("%.2f", SpectralClient.lastGpuMs()), String.format("%.4g", NativeBridge.exposure()));
                    screenshot(client, s.name() + "-rt.png");
                    if (Boolean.getBoolean("spectralgi.qaLinear")) {
                        Path file = dir.resolve(s.name() + "-linear.exr");
                        try {
                            ExrWriter.writeReconstruction(file, presenter.tracedWidth(), presenter.tracedHeight());
                            SpectralClient.LOG.info("PROMO: linear frame {} lights {}", file, NativeBridge.lightCount());
                        } catch (Exception e) {
                            SpectralClient.LOG.error("PROMO: failed to save linear frame {}", file, e);
                            state = 99;
                            client.scheduleStop();
                            return;
                        }
                    }
                    if (Boolean.getBoolean("spectralgi.qaLayers")) {
                        captureLayer(presenter.tracedTexture(), s.name() + "-trace.png");
                        captureLayer(presenter.skyPlate(), s.name() + "-sky.png");
                    }
                    if (Boolean.getBoolean("spectralgi.qaMovieScreen")) {
                        client.setScreen(new OfflineSettingsScreen(null, (RenderQueue.Job)null));
                        state = 9; frame = 0;
                        return;
                    }
                    if (Boolean.getBoolean("spectralgi.qaEnvironmentScreen")) {
                        client.setScreen(new EnvironmentScreen(null));
                        state = 4; frame = 0;
                        return;
                    }
                    if (SCOUT) { ++index; state = 0; return; }
                    if (s.recordMs() > 0) {
                        try {
                            long before = System.nanoTime();
                            Cinema.startRecording(12, 1280, 800);
                            SpectralClient.LOG.info("PROMO: recording started in {} ms", (System.nanoTime()-before)/1_000_000L);
                        } catch (Exception e) { SpectralClient.LOG.warn("PROMO: recording failed", e); }
                        triggered = false; state = 5; frame = 0; phase = System.nanoTime();
                    } else {
                        try {
                            int radius = Math.clamp(Integer.getInteger("spectralgi.qaCaptureRadius", 16), 1, 16);
                            SceneSnapshot scene = SceneSnapshot.capture(radius, 1280, 720);
                            Path file = dir.resolve(s.name() + ".sgscene");
                            scene.save(file);
                            SpectralClient.LOG.info("PROMO: snapshot {} ({} sections)", file, scene.sections.size());
                        } catch (Exception e) { SpectralClient.LOG.warn("PROMO: snapshot {} failed", s.name(), e); }
                        ++index; state = 0;
                    }
                }
            }
            case 9 -> {
                if (frame == 6) {
                    screenshot(client, s.name() + "-offline.png");
                    MovieScreenQa.edit(client);
                } else if (frame > 12) {
                    MovieScreenQa.verify(client);
                    screenshot(client, s.name() + "-movie.png");
                    // Do not call close() here. This QA pass must leave the user's defaults alone.
                    client.setScreen(null);
                    ++index; state = 0;
                }
            }
            case 7 -> {
                if (frame > 5) {
                    screenshot(client, s.name() + "-materials.png");
                    if (client.currentScreen instanceof EnvironmentScreen screen) {
                        screen.page(EnvironmentScreen.Page.TERRAIN);
                        frame = 0;
                        state = 8;
                    } else { ++index; state = 0; }
                }
            }
            case 8 -> {
                if (frame > 5) {
                    screenshot(client, s.name() + "-terrain.png");
                    client.setScreen(null);
                    ++index; state = 0;
                }
            }
            case 4 -> {
                if (frame > 5) {
                    screenshot(client, s.name() + "-environment.png");
                    if (client.currentScreen instanceof EnvironmentScreen screen) {
                        screen.page(EnvironmentScreen.Page.WEATHER);
                        frame = 0;
                        state = 6;
                    } else { ++index; state = 0; }
                }
            }
            case 6 -> {
                if (frame > 5) {
                    screenshot(client, s.name() + "-weather.png");
                    if (client.currentScreen instanceof EnvironmentScreen screen) {
                        screen.page(EnvironmentScreen.Page.WATER);
                        frame = 0;
                        state = 7;
                    } else { ++index; state = 0; }
                }
            }
            case 5 -> {                    // a cinema recording (base snapshot + per-frame stream)
                // Optional eighth field exercises motion and edits after the base snapshot.
                if (!triggered && Cinema.recording() && since(phase)*1000 >= s.recordMs()*.25) {
                    triggered = true;
                    for (String event : s.recordingEvents()) if (!event.isBlank()) command(client,event);
                }
                if (since(phase) * 1000 >= s.recordMs()) {
                    try {
                        SpectralClient.LOG.info("PROMO: recording {}", Cinema.stopRecording());
                    } catch (java.io.IOException e) {
                        SpectralClient.LOG.error("PROMO: recording failed", e);
                    }
                    ++index; state = 0;
                }
            }
            default -> {}
        }
    }
}
