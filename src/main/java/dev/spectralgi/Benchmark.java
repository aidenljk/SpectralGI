package dev.spectralgi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.world.Heightmap;
import org.lwjgl.glfw.GLFW;

/** This mode is opt-in and runs only after an actual game world is rendering. */
final class Benchmark {
    private record Shot(String label,String view,int flags) {}
    private static final Shot[] SHOTS = {
        new Shot("glass","glass",7), new Shot("water","water",7), new Shot("gallery","gallery",7),
        new Shot("water-no-caustics","water",5), new Shot("glass-no-dispersion","glass",3),
        new Shot("gallery-no-gi","gallery",6), new Shot("underwater","underwater",7),
        new Shot("overview","overview",7)
    };
    private final boolean suite = Boolean.getBoolean("spectralgi.qaSuite");
    private int shotIndex;
    private final int length = Settings.integer("qaFrames", 240, 30, 3600);
    private final int warmupSeconds = Settings.integer("qaWarmup", 8, 1, 180);
    private final Path directory = Path.of(System.getProperty("spectralgi.qaDir", "spectralgi-qa")).toAbsolutePath();
    private final String view = System.getProperty("spectralgi.qaView", "");
    private final boolean flight = Boolean.getBoolean("spectralgi.qaFlight");
    private boolean hideWindow = Boolean.getBoolean("spectralgi.qaBackground");
    // Continuous yaw and pitch in degrees/second. Bursts use a fixed 60 Hz clock.
    private final float pan = Settings.number("qaPan", 0, -360, 360);
    private final float tilt = Settings.number("qaTilt", 0, -90, 90);
    // QA: the last N measured frames are also saved as burst-NNN.png (frame-to-frame stability of a still view)
    private final int burst = Settings.integer("qaBurst", 0, 0, 240);
    private final java.util.List<NativeImage> bursts = new java.util.ArrayList<>();
    private boolean flying;
    private double initialZ;
    private int peakQuads;
    private int minWidth=Integer.MAX_VALUE, maxWidth;
    private final double[] wall = new double[length], gpu = new double[length];
    private final int[] widths = new int[length], heights = new int[length], sections = new int[length];
    private final int[] frames = new int[length], quads = new int[length];
    private final float[] exposures = new float[length];
    private final float[][] lenses = new float[length][];
    private long start, last, stable;
    private int samples, lastCount = -1, frameNumber;
    private boolean complete, hidHud, oldHud;

    void frame(boolean traced, boolean failed, double gpuMs, int width, int height, int flags, int bounces, int photonGrid, String transfer) {
        MinecraftClient client = MinecraftClient.getInstance();
        // Keep desktop mouse input out of scripted rotations. Offscreen QA uses a
        // private game directory with pauseOnLostFocus:false, not a player's save.
        if (hideWindow) {
            if (client.options.pauseOnLostFocus)
                throw new IllegalStateException("Background QA requires pauseOnLostFocus:false");
            GLFW.glfwHideWindow(client.getWindow().getHandle());
            hideWindow = false;
        }
        if (complete || client.world == null || client.player == null) return;
        ++frameNumber;
        long now = System.nanoTime();
        if (!hidHud) {
            oldHud = client.options.hudHidden;
            client.options.hudHidden = true;
            hidHud = true;
            start = now;
            if (flight && client.isInSingleplayer()) startForestFlight(client);
            String selectedView=suite?SHOTS[shotIndex].view():view;
            if (suite) SpectralClient.qaFlags(SHOTS[shotIndex].flags());
            // Optional fixed world time (ticks) for night / dusk lighting captures.
            int worldTime=Settings.integer("qaWorldTime", -1, -1, 23999);
            if (worldTime >= 0 && client.isInSingleplayer())
                client.player.networkHandler.sendChatCommand("time set " + worldTime);
            if (client.isInSingleplayer() && java.util.Set.of("overview", "water", "glass", "gallery", "underwater").contains(selectedView))
                client.player.networkHandler.sendChatCommand("function spectral_atrium:" + selectedView);
        }
        long previous = last; last = now;
        if (failed || (!traced && now - start > 90_000_000_000L)) {
            complete = true;
            SpectralClient.LOG.error("QA FAILED: no traced terrain frame, see renderer log");
            client.options.hudHidden = oldHud;
            client.scheduleStop();
            return;
        }
        if (!traced || (client.currentScreen != null && !(client.currentScreen instanceof SettingsScreen) && !(client.currentScreen instanceof OfflineSettingsScreen) && !(client.currentScreen instanceof RenderQueueScreen) && !(client.currentScreen instanceof JobScreen)) || previous == 0) return;
        int count = Scene.count();
        if (count != lastCount || Scene.pending()) {
            stable = now;
            lastCount = count;
        }
        // Only wait before the first sample. Waiting again on a section upload during a pan
        // both hid streaming costs and put seconds of unrecorded frames between screenshots.
        if (samples == 0 && (now - start < warmupSeconds * 1_000_000_000L
                || (now - stable < 1_500_000_000L && now - start < 35_000_000_000L))) return;
        if (flight && !flying) {
            client.player.networkHandler.sendChatCommand("function spectral_flight:go");
            flying = true;
            initialZ = client.player.getZ();
        }
        if (flight && samples % 20 == 0) peakQuads=Math.max(peakQuads,Scene.quads());
        // (while bursting, a fixed 1/60 s step: screenshot stalls would otherwise make the per-frame turn irregular)
        // changeLookDirection turns like the mouse does (yaw and the interpolation's previous yaw together; 0.15 deg per unit)
        if (pan != 0 || tilt != 0) {
            double units = (burst > 0 ? 1.0 / 60 : (now - previous) * 1e-9) / .15;
            client.player.changeLookDirection(pan * units, tilt * units);
        }
        wall[samples] = (now - previous) * 1e-6;
        minWidth=Math.min(width,minWidth); maxWidth=Math.max(width,maxWidth);
        gpu[samples] = gpuMs;
        widths[samples] = width;
        heights[samples] = height;
        sections[samples] = count;
        frames[samples] = frameNumber;
        exposures[samples] = SpectralClient.lastExposure();
        lenses[samples] = SpectralClient.lastLens();
        if (burst > 0) quads[samples] = Scene.quads();
        // Kept in memory and written after the last frame: writing each PNG at once stalled every burst frame ~500 ms,
        // so animated water advanced half a second per captured frame (not what is seen at play frame rates).
        if (burst > 0 && samples >= length - burst) bursts.add(ScreenshotRecorder.takeScreenshot(client.getFramebuffer()));
        if (++samples < length) return;
        complete = true;
        Path target=suite?directory.resolve(SHOTS[shotIndex].label()):directory;
        boolean saved=false;
        try {
            Files.createDirectories(target);
            try (NativeImage image = ScreenshotRecorder.takeScreenshot(client.getFramebuffer())) {
                image.writeTo(target.resolve("minecraft.png"));
            }
            for (int i = 0; i < bursts.size(); ++i)
                try (NativeImage image = bursts.get(i)) { image.writeTo(target.resolve(String.format(Locale.ROOT, "burst-%03d.png", i))); }
            bursts.clear();
            StringBuilder csv = new StringBuilder("frame,wall_ms,optix_ms,internal_width,sections,render_frame,exposure,internal_height");
            csv.append(",forward_x,forward_y,forward_z,tan_half_fov,eye_x,eye_y,eye_z");
            if (burst > 0) csv.append(",quads");
            for (int i = 0; i < samples; ++i) {
                csv.append(String.format(Locale.ROOT, "%n%d,%.4f,%.4f,%d,%d", i+1, wall[i], gpu[i], widths[i], sections[i]));
                csv.append(',').append(frames[i]).append(',').append(exposures[i]);
                float[] lens = lenses[i];
                csv.append(',').append(heights[i]);
                csv.append(',').append(lens[3]).append(',').append(lens[4]).append(',').append(lens[5]).append(',').append(lens[12]);
                csv.append(',').append(lens[0]).append(',').append(lens[1]).append(',').append(lens[2]);
                if (burst > 0) csv.append(',').append(quads[i]);
            }
            csv.append('\n');
            Files.writeString(target.resolve("frames.csv"), csv);
            Arrays.sort(wall); Arrays.sort(gpu);
            String summary = String.format(Locale.ROOT,
                    "frames=%d display=%dx%d internal=%dx%d transfer=%s sections=%d quads=%d flags=%d bounces=%d photonGrid=%d wall_p50_ms=%.3f wall_p95_ms=%.3f optix_p50_ms=%.3f optix_p95_ms=%.3f mean_fps=%.2f%n",
                    samples, client.getFramebuffer().viewportWidth, client.getFramebuffer().viewportHeight,
                    width, height, transfer, count, Scene.quads(), flags, bounces, photonGrid, percentile(wall,.50),
                    percentile(wall,.95), percentile(gpu,.50), percentile(gpu,.95), 1000.0/Arrays.stream(wall).average().orElseThrow());
            long over=Arrays.stream(wall).filter(ms -> ms > 1000.0/60).count();
            summary+=String.format(Locale.ROOT,"wall_p99_ms=%.3f optix_p99_ms=%.3f over_16.7ms_pct=%.1f%n",
                                   percentile(wall,.99),percentile(gpu,.99),100.0*over/samples);
            if (flying) summary+=String.format(Locale.ROOT,"flight_distance_blocks=%.1f peak_resident_quads=%d%n",
                                               Math.abs(initialZ-client.player.getZ()),peakQuads);
            summary+=String.format(Locale.ROOT,"internal_width_range=%d..%d%n",minWidth,maxWidth);
            if (burst > 0) summary+="burst_frames=" + Math.min(length, burst)
                    + " yaw_step=" + pan/60.0 + " pitch_step=" + tilt/60.0 + "\n";
            summary+=String.format(Locale.ROOT,"exposure=%.4f history=%.2f%n",NativeBridge.exposure(),NativeBridge.historyLength());
            Files.writeString(target.resolve("summary.txt"), summary);
            saved=true;
            SpectralClient.LOG.info("QA COMPLETE {}", summary.trim());
        } catch (IOException e) {
            SpectralClient.LOG.error("QA export failed", e);
        } finally {
            client.options.hudHidden = oldHud;
            if (saved && suite && ++shotIndex<SHOTS.length) {
                hidHud=false; complete=false;
                last=0; stable=0; samples=0; lastCount=-1; minWidth=Integer.MAX_VALUE; maxWidth=0;
            } else client.scheduleStop();
        }
    }

    private static void startForestFlight(MinecraftClient client) {
        var server=client.getServer();
        var playerId=client.player.getUuid();
        server.execute(() -> {
            var world=server.getOverworld();
            var chunks=world.getChunkManager();
            var generator=chunks.getChunkGenerator();
            // Score the actual generator's sea-floor height over a 320-block flight.
            // An assigned forest biome can still be deep ocean at arbitrary coordinates.
            int bestX=0,bestZ=0,bestY=100,bestScore=Integer.MIN_VALUE;
            for (int iz=0;iz<5;iz++) for (int ix=0;ix<5;ix++) {
                int x=512*(ix-2)+8,z=512*(iz-2)+96;
                int low=320,high=-64,land=0;
                for (int j=0;j<=5;j++) {
                    int h=generator.getHeight(x,z-64*j,Heightmap.Type.OCEAN_FLOOR_WG,world,chunks.getNoiseConfig());
                    if (h>=67) land++;
                    low=Math.min(low,h); high=Math.max(high,h);
                }
                int score=land*100-Math.abs(low-76)-(high-low);
                if (score>bestScore) { bestX=x; bestY=high+19; bestZ=z; bestScore=score; }
            }
            var player=server.getPlayerManager().getPlayer(playerId);
            if (player==null) return;
            var source=player.getCommandSource().withLevel(4);
            server.getCommandManager().executeWithPrefix(source,"function spectral_flight:prepare");
            server.getCommandManager().executeWithPrefix(source,"tp @s "+bestX+" "+bestY+" "+bestZ+" 180 25");
            SpectralClient.LOG.info("Streaming benchmark route starts at {} {} {}",bestX,bestY,bestZ);
        });
    }

    private static double percentile(double[] sorted, double q) {
        return sorted[(int)Math.ceil(q * sorted.length) - 1];
    }
}
