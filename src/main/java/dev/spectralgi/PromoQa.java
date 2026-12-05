package dev.spectralgi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;

/**
 * Promo capture session (a throw-away game copy only): -Dspectralgi.qaPromo=<shots file> -Dspectralgi.qaDir=<dir>.
 * Shots file, one per line: name|time of day|commands run as op, ';'-separated|settle seconds  (a name starting with
 * "video" records a cinema base instead: ...|seconds of recording as a fifth field). Per shot: spectator mode, clear
 * weather, frozen time, the commands; once the traced scene is stable a vanilla screenshot (Spectral GI off: "RTX OFF"),
 * a real-time screenshot (on), and a scene snapshot <name>.sgscene (radius 16 chunks, 1280x720) in the capture
 * directory. Then the game quits. Log lines "PROMO ...".
 */
final class PromoQa {
    private PromoQa() {}
    static final String FILE = System.getProperty("spectralgi.qaPromo", "");
    static final boolean ENABLED = !FILE.isEmpty();
    /** -Dspectralgi.qaPromoScout=true: real-time screenshots only (no RTX OFF shot, no snapshot) - to look for views. */
    static final boolean SCOUT = Boolean.getBoolean("spectralgi.qaPromoScout");
    private record Shot(String name, int time, String[] commands, int settleMs, int recordMs) {}
    private static List<Shot> shots;
    private static int index, frame, state, lastCount = -1;
    private static long start, stableSince, phase;           // nanoTime: waits are in seconds (the game may run at 150 fps)
    private static double since(long t) { return (System.nanoTime() - t) * 1e-9; }
    private static Path dir;

    private static void load() {
        shots = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(Path.of(FILE))) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] f = line.split("\\|");
                shots.add(new Shot(f[0].trim(), Integer.parseInt(f[1].trim()), f[2].split(";"), (int)(Float.parseFloat(f[3].trim()) * 1000),
                        f.length > 4 ? (int)(Float.parseFloat(f[4].trim()) * 1000) : 0));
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

    /** Called from SpectralClient.render every frame (also while tracing is off). */
    static void frame(MinecraftClient client) {
        if (shots == null) load();
        if (client.world == null || client.player == null) return;
        client.options.hudHidden = true;
        if (index >= shots.size()) { if (state != 99) { state = 99; SpectralClient.LOG.info("PROMO: done"); client.scheduleStop(); } return; }
        Shot s = shots.get(index);
        ++frame;
        switch (state) {
            case 0 -> {                    // set up the shot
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
                if (since(phase) > 5.0) {
                    SpectralClient.LOG.info("PROMO: stats {} sections {} quads {} gpu {} ms exposure {}", s.name(), Scene.count(), Scene.quads(),
                            String.format("%.2f", SpectralClient.lastGpuMs()), String.format("%.4g", NativeBridge.exposure()));
                    screenshot(client, s.name() + "-rt.png");
                    if (SCOUT) { ++index; state = 0; return; }
                    if (s.recordMs() > 0) {
                        try {
                            Cinema.startRecording(12, 1280, 800);
                            SpectralClient.LOG.info("PROMO: recording started");
                        } catch (Exception e) { SpectralClient.LOG.warn("PROMO: recording failed", e); }
                        state = 5; frame = 0; phase = System.nanoTime();
                    } else state = 4;
                }
            }
            case 4 -> {                    // the snapshot of the shot
                try {
                    SceneSnapshot scene = SceneSnapshot.capture(16, 1280, 720);
                    Path file = dir.resolve(s.name() + ".sgscene");
                    scene.save(file);
                    SpectralClient.LOG.info("PROMO: snapshot {} ({} sections)", file, scene.sections.size());
                } catch (Exception e) { SpectralClient.LOG.warn("PROMO: snapshot {} failed", s.name(), e); }
                ++index; state = 0;
            }
            case 5 -> {                    // a cinema recording (base snapshot + per-frame stream)
                if (since(phase) * 1000 >= s.recordMs()) {
                    Path rec = Cinema.stopRecording();
                    SpectralClient.LOG.info("PROMO: recording {}", rec);
                    ++index; state = 0;
                }
            }
            default -> {}
        }
    }
}
