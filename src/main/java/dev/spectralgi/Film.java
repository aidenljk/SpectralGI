package dev.spectralgi;

import dev.spectralgi.FilmScript.Action;
import dev.spectralgi.FilmScript.Key;
import dev.spectralgi.FilmScript.Spec;
import dev.spectralgi.api.Environment;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.option.Perspective;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.server.command.CommandOutput;
import net.minecraft.text.Text;
import net.minecraft.util.Util;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Scripted third-person shots with the real-time renderer, for films (a throw-away game directory only: it runs
 * server commands as an operator and drives the player). -Dspectralgi.film=<control folder>:
 *   inbox/NAME.shot  scripts, taken in name order; a finished script moves to done/
 *   out/NAME/        NAME.mkv (frames piped to -Dspectralgi.filmFfmpeg, default "ffmpeg"), PNG stills, frames.csv,
 *                    summary.txt
 *   film.log         what the director did (also in the game log, "FILM ...")
 *   quit             any file of this name ends the game after the current shot
 *
 * The game clock is taken over (Util.nanoTimeSupplier): every rendered frame advances it by 1 / fps seconds, for the
 * client's tick counter and the integrated server alike. A frame may take any time to render, read back and encode:
 * the film still plays at game speed and no frame is dropped or repeated. summary.txt reports the GPU time per
 * frame, so a shot can be checked against the frame time its settings would need at play speed.
 *
 * A script is a list of lines. A leading # or trailing # followed by a space starts a comment.
 * Times are seconds, frame 0 is at 0 and the pre-roll before it is
 * negative:
 *   name ID | frames N | fps N | out video|png|both|none | every N | preroll S | settle S | smooth POS LOOK YAW
 *   speed X              game time per film time (0.5: slow motion at half speed; script times stay film seconds)
 *   set KEY VALUE        bounces, dlss, denoiser (0 none: the traced frame as it is, 1 OptiX, 2 DLSS Ray Reconstruction),
 *                        spectrum (rgb | full | balanced | fast), reference (on | off), flags, cache, restir, restirgi, ev,
 *                        exposure (auto | lock | a multiplier),
 *                        ambient (fill light where nothing else reaches, e.g. .02 in the End; ev, haze, ambient,
 *                        aerial and fov return to their defaults at the start of every shot),
 *                        snowCoating (off or mm,radius), bubbles (off or falls,wake),
 *                        bubbleVolumes (underwater, same syntax as fogVolumes),
 *                        heightFog (off or density,baseY,falloff,g), fogVolumes (off or worldX,y,worldZ,rx,ry,rz,density),
 *                        suntilt, moonDiameter (0.1..6.5 degrees), aerial, cloudIce (off or 0..1), farbounces, entities, blockmodels, modellimit (0..4096), traced (none | boats | player | all), fov (degrees,
 *                        0 = the game's), distance
 *   time TICKS           time of day (the day cycle stops)
 *   weather clear|rain|thunder   (clear unless the script says otherwise; the weather cycle stops)
 *   run COMMAND          server command, as the player with operator rights
 *   dimension overworld|the_nether|the_end   where the player and ground lines below it go (overworld at first)
 *   player X Y Z [YAW PITCH]  absolute X and Z wait for the destination and its eight neighbours
 *   loaded X Z            wait for the column before issuing more commands
 *   ground X Z [YAW PITCH]   the player onto the surface at X Z (waits for the terrain to load there)
 *   wait S               the set-up pauses (real seconds) before its next line
 *   at T VERB ...        walk X Z [X Z ...] | speed walk|sprint|sneak | stop | turn YAW [S] | pitch DEG [S] |
 *                        face X Y Z [S] | hold KEY on|off | press KEY | cmd COMMAND | set KEY VALUE | timelapse TICKS |
 *                        tick COMMAND | tick off (a server command run every game tick from then on) |
 *                        fly SELECTOR X0 Y0 Z0 X1 Y1 Z1 SECONDS [YAW PITCH] (moves an entity along a line) |
 *                        find BLOCK [RADIUS] (logs where the loaded chunks around the player have that block) |
 *                        models (logs primary entities and block models in the last live frame) |
 *                        entities [RADIUS] (logs the entities the client has around the player) |
 *                        snapshot NAME [CHUNKS] (out/SHOT/NAME.sgscene: this frame's view for the offline
 *                        renderer, the scene within CHUNKS of the camera, default 12) |
 *                        map [RADIUS] (out/NAME/map.txt: the ground around the player, one character per column) |
 *                        floor [RADIUS] (out/NAME/floor.txt: the same for the cave floor at the player's level) |
 *                        caverns [RADIUS] (logs the largest roofed halls in the loaded chunks around the player)
 *                        (KEY: forward back left right jump sneak sprint attack use)
 *   cam T pos SPEC [look SPEC] [fov DEG] [ease]
 *                        SPEC: w X Y Z (world) | p DX DY DZ (from the player's feet) | h RIGHT UP FORWARD (from the
 *                        feet, in the player's heading). The camera runs on a Catmull-Rom spline through the keys,
 *                        each evaluated for the (smoothed) player of the current frame; "ease" stops at the key.
 */
final class Film {
    private Film() {}
    static final String DIR = System.getProperty("spectralgi.film", "");
    static final boolean ENABLED = !DIR.isEmpty();
    private static final String FFMPEG = System.getProperty("spectralgi.filmFfmpeg", "ffmpeg");
    private static final boolean SHOW_WINDOW = Boolean.getBoolean("spectralgi.filmWindow");
    private static final int CLOCK_FPS = Settings.integer("filmFps", 24, 1, 240);
    private static final int LOAD_SCALE = Settings.integer("filmLoadScale", 5, 1, 8);
    private static final FilmScript.Settle terrain = new FilmScript.Settle();

    private enum Phase { IDLE, SETUP, SETTLE, ROLL, RECORD }
    private static Phase phase = Phase.IDLE;
    private static FilmScript shot;
    private static Path root;
    private static boolean started, hidden, stopping;
    private static final net.minecraft.util.TimeSupplier.Nanoseconds FILM_CLOCK = Film::nanos;
    private static net.minecraft.util.TimeSupplier.Nanoseconds priorClock;
    static LiveTransport sampling;
    private static Boolean previousReference;
    static dev.spectralgi.api.HeightFog layer;
    static String volumes, bubbleVolumes;
    static dev.spectralgi.api.BubbleField bubbles;
    static dev.spectralgi.api.SnowCoating coating;
    static int transport;
    private static volatile long clockBase, clockFrames;   // read by the server thread too
    private static volatile long clockNanos;               // game time since the take-over
    private static double speed = 1;
    private static long lastPoll, lastReal;
    private static int frameIndex, nextAction, nextSnapshot, lastAge = -1;

    /** A hidden director has no image consumer until the camera and
     * settings of the next shot are known. A visible preview stays live. */
    static boolean betweenTakes() {
        return ENABLED && !SHOW_WINDOW && (phase == Phase.IDLE || phase == Phase.SETUP);
    }

    /** Spend more CPU time uploading and rebuilding terrain before preroll only. */
    static int loadScale() {
        return ENABLED && (phase == Phase.SETTLE || waitingSince != 0) && !stopping ? LOAD_SCALE : 1;
    }

    /** The invisible operator can be far in front of a detached film camera. */
    static boolean observer(net.minecraft.entity.Entity entity) {
        return ENABLED && shot != null && entity == MinecraftClient.getInstance().player && entity.isSpectator();
    }
    private static double scriptTime;
    private static float fov;

    // the player's controller
    private static final ArrayDeque<double[]> path = new ArrayDeque<>();
    private static double turnFrom, turnTo, turnStart, turnSeconds, pitchFrom, pitchTo, pitchStart, pitchSeconds;
    private static boolean turning, pitching, exposureLock;
    private static int timelapse;
    private static String tickCommand;
    private static final ArrayList<Object[]> flights = new ArrayList<>();   // {selector, {from, to, seconds, start}, rotation}
    private static final List<KeyBinding> pressed = new ArrayList<>();
    private static final ArrayDeque<Object[]> taps = new ArrayDeque<>();   // {KeyBinding, frames left}

    // the smoothed player the camera refers to
    private static Vec3d refPos, refLook;
    private static double refYaw;
    private static long refFrame = -1;
    private static double[] pose;
    private static int buried;   // recorded frames with the camera inside a solid block

    // capture
    private static FilmEncoder encoder;
    private static ByteBuffer pixels;
    private static StringBuilder csv;
    private static final ArrayList<Double> gpuTimes = new ArrayList<>(), wallTimes = new ArrayList<>();

    private static long nanos() { return clockBase + clockNanos; }

    private static void log(String message) {
        SpectralClient.LOG.info("FILM {}", message);
        try {
            Files.writeString(root.resolve("film.log"), java.time.LocalTime.now().withNano(0) + " " + message + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {}
    }

    /** The client keeps rendering the disconnect screen during shutdown. Never close it. */
    static void stop() {
        if (stopping) return;
        stopping = true;
        if (priorClock != null && Util.nanoTimeSupplier == FILM_CLOCK) Util.nanoTimeSupplier = priorClock;
        if (shot != null || encoder != null) abort();
    }

    /** End of every frame, including loading and disconnect screens. */
    static void frame(MinecraftClient client, boolean compiling, boolean presented, boolean rendererFailed) {
        if (stopping) return;
        if (!client.isRunning()) { if (started) stop(); return; }
        if (!hidden && !SHOW_WINDOW) { GLFW.glfwHideWindow(client.getWindow().getHandle()); hidden = true; }
        if (client.world == null || client.player == null) return;
        // A fatal trace error switches gameplay to vanilla. A take must
        // never silently archive that fallback as a successful GI shot.
        if (rendererFailed && shot != null) {
            log(shot.name + ": failed: renderer unavailable");
            abort();
            return;
        }
        if (compiling) {
            // The take's clock stays still. Avoid spinning a hidden
            // raster window at thousands of frames per second.
            if (hidden) java.util.concurrent.locks.LockSupport.parkNanos(12_000_000L);
            return;
        }
        if (!presented) transport = 0;
        try {
            if (!started) start(client);
            ++clockFrames;
            clockNanos += Math.round(1e9 / CLOCK_FPS * (phase == Phase.ROLL || phase == Phase.RECORD ? speed : 1));
            step(client, presented);
        } catch (IOException | RuntimeException e) {
            log("failed: " + e);
            SpectralClient.LOG.error("FILM", e);
            abort();
        }
    }

    private static void start(MinecraftClient client) throws IOException {
        root = Path.of(DIR).toAbsolutePath();
        for (String d : new String[]{"inbox", "done", "out"}) Files.createDirectories(root.resolve(d));
        if (client.options.pauseOnLostFocus) throw new IllegalStateException("Film capture requires pauseOnLostFocus:false");
        clockBase = Util.getMeasuringTimeNano();
        clockFrames = 0; clockNanos = 0;
        priorClock = Util.nanoTimeSupplier;
        Util.nanoTimeSupplier = FILM_CLOCK;
        client.options.hudHidden = true;
        client.options.getShowAutosaveIndicator().setValue(false);
        // Held keys are read by the game's own input handling, which mines only with the cursor locked to a focused
        // window. The window is hidden and never has the focus, so the real mouse and keyboard stay out.
        client.onWindowFocusChanged(true);
        client.mouse.lockCursor();
        started = true;
        log("ready: " + client.getFramebuffer().textureWidth + "x" + client.getFramebuffer().textureHeight + ", clock " + CLOCK_FPS + " fps, control folder " + root);
    }

    private static void step(MinecraftClient client, boolean presented) throws IOException {
        long now = System.nanoTime();
        double wallMs = lastReal == 0 ? 0 : (now - lastReal) * 1e-6;
        lastReal = now;
        client.getToastManager().clear();
        // No screen may stay open: a death screen stops the server from loading terrain around the player, and the
        // credits wait for a key before the player returns from the End.
        var screen = client.currentScreen;
        if (screen instanceof net.minecraft.client.gui.screen.DeathScreen) { log("the player died: respawning"); client.player.requestRespawn(); client.setScreen(null); }
        else if (screen instanceof net.minecraft.client.gui.screen.CreditsScreen || (screen != null && screen.shouldPause())) screen.close();
        switch (phase) {
            case IDLE -> {
                if (now - lastPoll < 400_000_000L) { idle(); return; }
                lastPoll = now;
                if (Files.exists(root.resolve("quit"))) { Files.delete(root.resolve("quit")); log("quit"); stop(); client.scheduleStop(); return; }
                Path next = nextScript();
                if (next == null) { idle(); return; }
                try { shot = FilmScript.parse(next, CLOCK_FPS); } catch (IOException e) {
                    // a script that cannot be read must not be tried again and again
                    log("rejected: " + e.getMessage());
                    Files.move(next, root.resolve("done").resolve(next.getFileName() + ".rejected"), StandardCopyOption.REPLACE_EXISTING);
                    return;
                }
                phase = Phase.SETUP; setupStep = -1;
            }
            case SETUP -> {
                if (!setup(client, now)) return;
                phase = Phase.SETTLE;
                terrain.reset(now);
            }
            case SETTLE -> {
                // sections uploaded and their number unchanged for a while; a far teleport generates terrain first
                int count = Scene.count();
                boolean stable = terrain.ready(now, shot.settle, count, Scene.rebuilding(), Scene.streaming());
                if (!stable && !terrain.timedOut(now)) return;
                if (!stable) log("the scene did not settle in 120 s: " + count + " sections");
                scriptTime = -shot.preroll; frameIndex = 0; nextAction = nextSnapshot = 0; speed = shot.speed;
                phase = Phase.ROLL;
                log(shot.name + ": rolling, " + count + " sections, " + Scene.quads() + " quads");
                advance(client);
            }
            case ROLL -> {
                snapshots(client, false, presented);
                scriptTime += 1.0 / CLOCK_FPS;
                if (scriptTime > -.5 / CLOCK_FPS) {
                    scriptTime = 0;
                    if (exposureLock && SpectralClient.lastExposure() > 0) CameraFrame.manual = SpectralClient.lastExposure();
                    begin(client);
                    phase = Phase.RECORD;
                }
                advance(client);
            }
            case RECORD -> {
                capture(client, wallMs);
                snapshots(client, true, presented);
                if (++frameIndex >= shot.frames) { finish(client); return; }
                scriptTime = frameIndex / (double)CLOCK_FPS;
                advance(client);
            }
        }
    }

    private static void idle() {
        try { Thread.sleep(40); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static Path nextScript() throws IOException {
        try (var list = Files.list(root.resolve("inbox"))) {
            return list.filter(p -> p.getFileName().toString().endsWith(".shot")).sorted().findFirst().orElse(null);
        }
    }

    // ---- settings and commands

    private static void set(MinecraftClient client, String text) {
        String[] f = text.trim().split("\\s+");
        String v = f.length > 1 ? f[1] : "";
        switch (f[0]) {
            case "bounces" -> SpectralClient.bounces = Math.clamp(Integer.parseInt(v), 2, 12);
            case "dlss" -> SpectralClient.dlssQuality = Math.clamp(Integer.parseInt(v), -1, 5);
            case "denoiser" -> SpectralClient.denoiser = Math.clamp(Integer.parseInt(v), 0, 2);
            case "spectrum" -> sampling = LiveTransport.parse(v);
            case "reference" -> {
                if (previousReference == null) previousReference = SpectralClient.reference;
                SpectralClient.reference = on(v);
            }
            case "bubbles" -> {
                bubbles = dev.spectralgi.api.BubbleField.parse(v);
                WeatherState.settingsChanged();
            }
            case "bubbleVolumes" -> {
                bubbleVolumes = v;
                WeatherState.settingsChanged();
            }
            case "fogVolumes" -> {
                volumes = v;
                WeatherState.settingsChanged();
            }
            case "snowCoating" -> {
                coating = dev.spectralgi.api.SnowCoating.parse(v);
                WeatherState.settingsChanged();
            }
            case "heightFog" -> {
                layer = dev.spectralgi.api.HeightFog.parse(v);
                WeatherState.settingsChanged();
            }
            case "cloudIce" -> {
                WeatherState.cloudIce = FilmScript.cloudIce(v);
                WeatherState.settingsChanged();
            }
            case "flags" -> SpectralClient.flags = Integer.parseInt(v);
            case "cache" -> SpectralClient.neuralCache = on(v);
            case "restir" -> SpectralClient.restir = on(v);
            case "restirgi" -> SpectralClient.restirGi = on(v);
            case "ev" -> CameraFrame.ev = Float.parseFloat(v);
            case "exposure" -> {
                exposureLock = v.equals("lock");
                if (v.equals("auto") || exposureLock) CameraFrame.manual = 0; else CameraFrame.manual = Float.parseFloat(v);
            }
            case "haze" -> CameraFrame.haze = Float.parseFloat(v);
            case "ambient" -> CameraFrame.ambient = Float.parseFloat(v);
            case "suntilt" -> CameraFrame.sunTilt = Float.parseFloat(v);
            case "moondiameter" -> {
                WeatherState.moonDiameter = SceneEdits.number("moon-diameter", v, .1f, Environment.MAX_MOON_DIAMETER);
                WeatherState.settingsChanged();
            }
            case "aerial" -> CameraFrame.aerialStrength = Float.parseFloat(v);
            case "farbounces" -> CameraFrame.farBounces = Integer.parseInt(v);
            case "entities" -> LiveEntities.enabled = on(v);
            case "blockmodels" -> BlockModels.enabled = on(v);
            case "modellimit" -> BlockModels.liveLimit = Integer.parseInt(v);
            case "traced" -> LiveEntities.traced = FilmScript.traced(v);
            case "fov" -> fov = Float.parseFloat(v);
            case "distance" -> client.options.getViewDistance().setValue(Integer.parseInt(v));
            default -> throw new IllegalArgumentException("set " + f[0]);
        }
        Presets.manual();
    }

    private static boolean on(String v) { return v.equals("on") || v.equals("true") || v.equals("1"); }

    /** A server command as the player with operator rights, without its feedback (commands run every tick). */
    private static void quiet(MinecraftClient client, String command) {
        var server = client.getServer();
        if (server == null || client.player == null) return;
        var id = client.player.getUuid();
        server.execute(() -> {
            var player = server.getPlayerManager().getPlayer(id);
            if (player != null) server.getCommandManager().executeWithPrefix(player.getCommandSource().withLevel(4).withSilent(), command);
        });
    }

    /** Runs a server command as the player with operator rights; what it reports goes to the log. */
    private static void command(MinecraftClient client, String command) {
        var server = client.getServer();
        if (server == null || client.player == null) { log("no integrated server for: " + command); return; }
        var id = client.player.getUuid();
        server.execute(() -> {
            var player = server.getPlayerManager().getPlayer(id);
            if (player == null) return;
            CommandOutput output = new CommandOutput() {
                @Override public void sendMessage(Text message) { log("  " + command + " -> " + message.getString()); }
                @Override public boolean shouldReceiveFeedback() { return true; }
                @Override public boolean shouldTrackOutput() { return true; }
                @Override public boolean shouldBroadcastConsoleToOps() { return false; }
            };
            server.getCommandManager().executeWithPrefix(player.getCommandSource().withLevel(4).withOutput(output), command.trim());
        });
    }

    private static int setupStep, denoiser = -1;
    private static long setupResume;

    /** The set-up lines in script order; false while one of them waits (a pause, or terrain still loading). */
    private static boolean setup(MinecraftClient client, long now) throws IOException {
        if (setupStep < 0) {
            log(shot.name + ": setup (" + shot.frames + " frames, " + shot.keys.size() + " camera keys, " + shot.actions.size() + " actions, " + shot.snapshots.size() + " snapshots)");
            release();
            path.clear(); turning = pitching = false; timelapse = 0; tickCommand = null; flights.clear(); exposureLock = false; fov = 0;
            if (denoiser < 0) denoiser = SpectralClient.denoiser; else SpectralClient.denoiser = denoiser;   // a shot's own choice ends with it
            CameraFrame.manual = 0; CameraFrame.ev = 0; CameraFrame.haze = 0;
            CameraFrame.ambient = CameraFrame.DEFAULT_AMBIENT; CameraFrame.aerialStrength = CameraFrame.DEFAULT_AERIAL;
            refPos = null; pose = null;
            client.options.hudHidden = true;
            client.options.setPerspective(Perspective.THIRD_PERSON_BACK);
            setupStep = 0; setupResume = 0;
        }
        while (setupStep < shot.setup.size()) {
            if (now < setupResume) return false;
            var step = shot.setup.get(setupStep);
            switch (step.verb()) {
                case "set" -> set(client, step.text());
                case "wait" -> setupResume = now + (long)(Double.parseDouble(step.text()) * 1e9);
                case "loaded" -> {
                    var target = step.arrival();
                    String dimension = client.world.getRegistryKey().getValue().toString();
                    if (!target.ready(dimension, client.world.getChunkManager()::isChunkLoaded)) {
                        if (waitingSince == 0) waitingSince = now;
                        if (now - waitingSince >= 60_000_000_000L)
                            throw new IOException("Terrain did not load at " + step.text());
                        return false;
                    }
                    if (waitingSince != 0) log("  loaded " + step.text() + " in " + (now - waitingSince) / 1_000_000 + " ms");
                    waitingSince = 0;
                }
                default -> command(client, step.text());
            }
            ++setupStep;
        }
        return now >= setupResume;
    }
    private static long waitingSince;

    // ---- the player

    private static KeyBinding binding(MinecraftClient client, String name) {
        var o = client.options;
        return switch (name) {
            case "forward" -> o.forwardKey; case "back" -> o.backKey; case "left" -> o.leftKey; case "right" -> o.rightKey;
            case "jump" -> o.jumpKey; case "sneak" -> o.sneakKey; case "sprint" -> o.sprintKey;
            case "attack" -> o.attackKey; case "use" -> o.useKey;
            default -> throw new IllegalArgumentException("key " + name);
        };
    }

    private static void hold(KeyBinding key, boolean down) {
        key.setPressed(down);
        if (down && !pressed.contains(key)) pressed.add(key);
        if (!down) pressed.remove(key);
    }

    private static void release() {
        for (KeyBinding key : pressed) key.setPressed(false);
        pressed.clear(); taps.clear();
    }

    private static void act(MinecraftClient client, Action a) {
        String[] f = a.rest().isEmpty() ? new String[0] : a.rest().split("\\s+");
        ClientPlayerEntity player = client.player;
        switch (a.verb()) {
            case "walk" -> {
                path.clear();
                for (int i = 0; i + 1 < f.length; i += 2) path.add(new double[]{Double.parseDouble(f[i]), Double.parseDouble(f[i + 1])});
                turning = false;
            }
            case "speed" -> { hold(client.options.sprintKey, f[0].equals("sprint")); hold(client.options.sneakKey, f[0].equals("sneak")); }
            case "stop" -> { path.clear(); hold(client.options.forwardKey, false); }
            case "turn" -> { turnFrom = player.getYaw(); turnTo = turnFrom + MathHelper.wrapDegrees(Double.parseDouble(f[0]) - turnFrom);
                             turnStart = a.t(); turnSeconds = f.length > 1 ? Double.parseDouble(f[1]) : 0; turning = true; }
            case "pitch" -> { pitchFrom = player.getPitch(); pitchTo = Double.parseDouble(f[0]);
                              pitchStart = a.t(); pitchSeconds = f.length > 1 ? Double.parseDouble(f[1]) : 0; pitching = true; }
            case "face" -> {
                Vec3d eye = player.getEyePos();
                double dx = Double.parseDouble(f[0]) - eye.x, dy = Double.parseDouble(f[1]) - eye.y, dz = Double.parseDouble(f[2]) - eye.z;
                double seconds = f.length > 3 ? Double.parseDouble(f[3]) : 0;
                turnFrom = player.getYaw(); turnTo = turnFrom + MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(-dx, dz)) - turnFrom);
                pitchFrom = player.getPitch(); pitchTo = -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
                turnStart = pitchStart = a.t(); turnSeconds = pitchSeconds = seconds; turning = pitching = true;
            }
            case "hold" -> hold(binding(client, f[0]), on(f[1]));
            case "press" -> {
                KeyBinding key = binding(client, f[0]);
                KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(key.getBoundKeyTranslationKey()));
                key.setPressed(true);
                taps.add(new Object[]{key, new int[]{3}});
            }
            case "cmd" -> command(client, a.rest());
            case "set" -> set(client, a.rest());
            case "timelapse" -> timelapse = Integer.parseInt(f[0]);
            case "tick" -> tickCommand = a.rest().trim().equals("off") ? null : a.rest().trim();
            case "fly" -> {
                double[] line = new double[8];
                for (int i = 0; i < 7; ++i) line[i] = Double.parseDouble(f[i + 1]);
                line[7] = a.t();
                flights.add(new Object[]{f[0], line, f.length > 9 ? " " + f[8] + " " + f[9] : ""});
            }
            case "models" -> log(LiveEntities.describe());
            case "find", "entities", "map", "floor", "caverns" ->
                    log(FilmScout.inspect(client, root.resolve("out").resolve(shot.name), a.verb(), f));
            default -> throw new IllegalArgumentException("at " + a.t() + " " + a.verb());
        }
    }

    /** Read the completed render before advancing actions to the next time. */
    private static void snapshots(MinecraftClient client, boolean recording, boolean presented) throws IOException {
        while (nextSnapshot < shot.snapshots.size()) {
            var request = shot.snapshots.get(nextSnapshot);
            if (!request.due(scriptTime, recording)) return;
            if (!presented) throw new IOException("Missing traced frame for " + request.name());
            var fb = client.getFramebuffer();
            var scene = SceneSnapshot.capture(request.radius(), fb.textureWidth, fb.textureHeight);
            Path file = root.resolve("out").resolve(shot.name).resolve(request.name() + ".sgscene");
            scene.save(file);
            log(shot.name + ": snapshot " + file.getFileName() + " at " + (recording ? "frame " + frameIndex : "preroll")
                    + " (" + scriptTime + " s), " + scene.sections.size() + " sections, exposure " + scene.exposure);
            ++nextSnapshot;
        }
    }

    /** After a frame: the actions due and the player's controls for the ticks before the next frame. */
    private static void advance(MinecraftClient client) {
        while (nextAction < shot.actions.size() && shot.actions.get(nextAction).t() <= scriptTime + 1e-9) act(client, shot.actions.get(nextAction++));
        ClientPlayerEntity player = client.player;
        for (var it = taps.iterator(); it.hasNext(); ) {
            Object[] tap = it.next();
            if (--((int[])tap[1])[0] <= 0) { if (!pressed.contains((KeyBinding)tap[0])) ((KeyBinding)tap[0]).setPressed(false); it.remove(); }
        }
        if (timelapse != 0 && player.age != lastAge) command(client, "time add " + timelapse);
        if (tickCommand != null) for (int tick = lastAge; tick < player.age && tick < lastAge + 4; ++tick) quiet(client, tickCommand);
        for (var it = flights.iterator(); it.hasNext(); ) {
            Object[] flight = it.next();
            double[] l = (double[])flight[1];
            double u = Math.clamp((scriptTime - l[7]) / l[6], 0, 1);
            quiet(client, String.format(Locale.ROOT, "tp %s %.4f %.4f %.4f%s", flight[0], l[0] + (l[3] - l[0]) * u, l[1] + (l[4] - l[1]) * u, l[2] + (l[5] - l[2]) * u, flight[2]));
            if (u >= 1) it.remove();
        }
        lastAge = player.age;
        if (!path.isEmpty()) {
            double[] target = path.peek();
            double dx = target[0] - player.getX(), dz = target[1] - player.getZ();
            if (dx * dx + dz * dz < .16) {
                path.poll();
                if (path.isEmpty()) { hold(client.options.forwardKey, false); return; }
                target = path.peek(); dx = target[0] - player.getX(); dz = target[1] - player.getZ();
            }
            // steer like a hand on the mouse: at most 200 degrees per second, walking on through gentle bends
            double off = MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(-dx, dz)) - player.getYaw());
            double step = 200.0 / CLOCK_FPS;
            player.setYaw((float)(player.getYaw() + Math.clamp(off, -step, step)));
            hold(client.options.forwardKey, Math.abs(off) < 75);
        } else if (turning) {
            double u = turnSeconds <= 0 ? 1 : Math.clamp((scriptTime - turnStart) / turnSeconds, 0, 1);
            player.setYaw((float)(turnFrom + (turnTo - turnFrom) * smooth(u)));
            if (u >= 1) turning = false;
        }
        if (pitching) {
            double u = pitchSeconds <= 0 ? 1 : Math.clamp((scriptTime - pitchStart) / pitchSeconds, 0, 1);
            player.setPitch((float)(pitchFrom + (pitchTo - pitchFrom) * smooth(u)));
            if (u >= 1) pitching = false;
        }
    }

    private static double smooth(double u) { return u * u * (3 - 2 * u); }

    // ---- the camera

    private static Vec3d world(Spec s) {
        if (s.kind() == 'w') return new Vec3d(s.a(), s.b(), s.c());
        if (s.kind() == 'p') return refPos.add(s.a(), s.b(), s.c());
        // yaw 0 looks to +z, 90 to -x; right of that heading is -x at yaw 0
        double yaw = Math.toRadians(refYaw), fx = -Math.sin(yaw), fz = Math.cos(yaw);
        return refPos.add(-fz * s.a() + fx * s.c(), s.b(), fx * s.a() + fz * s.c());
    }

    private static Vec3d point(int i, boolean look) {
        List<Key> keys = shot.keys;
        Key k = keys.get(Math.clamp(i, 0, keys.size() - 1));
        if (!look) return world(k.pos());
        // a key without a target keeps the one before it; none at all: the player's chest
        for (int j = Math.clamp(i, 0, keys.size() - 1); j >= 0; --j) if (keys.get(j).look() != null) return world(keys.get(j).look());
        return refLook.add(0, 1.2, 0);
    }

    private static Vec3d spline(int i, double u, boolean look) {
        List<Key> keys = shot.keys;
        Key k0 = keys.get(i), k1 = keys.get(i + 1);
        Vec3d p0 = point(i, look), p1 = point(i + 1, look);
        double span = k1.t() - k0.t();
        Vec3d m0 = Vec3d.ZERO, m1 = Vec3d.ZERO;
        if (!k0.ease()) m0 = i > 0 ? p1.subtract(point(i - 1, look)).multiply(span / (k1.t() - keys.get(i - 1).t())) : p1.subtract(p0);
        if (!k1.ease()) m1 = i + 2 < keys.size() ? point(i + 2, look).subtract(p0).multiply(span / (keys.get(i + 2).t() - k0.t())) : p1.subtract(p0);
        double u2 = u * u, u3 = u2 * u;
        return p0.multiply(2 * u3 - 3 * u2 + 1).add(m0.multiply(u3 - 2 * u2 + u)).add(p1.multiply(-2 * u3 + 3 * u2)).add(m1.multiply(u3 - u2));
    }

    /** Camera mixin, every world render: {x, y, z, yaw, pitch} for this frame, or null for the game's own camera. */
    static double[] camera(float tickDelta) {
        if (!ENABLED || phase == Phase.IDLE || phase == Phase.SETUP || shot == null || shot.keys.isEmpty()) return null;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) return null;
        if (refFrame == clockFrames && pose != null) return pose;
        refFrame = clockFrames;
        Vec3d feet = client.player.getLerpedPos(tickDelta);
        double yaw = client.player.getYaw(tickDelta), dt = 1.0 / CLOCK_FPS;
        boolean rolling = phase == Phase.ROLL || phase == Phase.RECORD;
        if (refPos == null || !rolling || refPos.squaredDistanceTo(feet) > 64) { refPos = refLook = feet; refYaw = yaw; }
        else {
            refPos = refPos.lerp(feet, shot.posTau <= 0 ? 1 : 1 - Math.exp(-dt / shot.posTau));
            refLook = refLook.lerp(feet, shot.lookTau <= 0 ? 1 : 1 - Math.exp(-dt / shot.lookTau));
            refYaw += MathHelper.wrapDegrees(yaw - refYaw) * (shot.yawTau <= 0 ? 1 : 1 - Math.exp(-dt / shot.yawTau));
        }
        List<Key> keys = shot.keys;
        double t = rolling ? scriptTime : -shot.preroll;
        Vec3d eye, target;
        double keyFov;
        if (keys.size() == 1 || t <= keys.get(0).t()) { eye = point(0, false); target = lookPoint(0); keyFov = keys.get(0).fov(); }
        else if (t >= keys.get(keys.size() - 1).t()) { eye = point(keys.size() - 1, false); target = lookPoint(keys.size() - 1); keyFov = lastFov(keys.size() - 1); }
        else {
            int i = 0;
            while (t >= keys.get(i + 1).t()) ++i;
            double u = (t - keys.get(i).t()) / (keys.get(i + 1).t() - keys.get(i).t());
            eye = spline(i, u, false);
            target = splineLook(i, u);
            double a = lastFov(i), b = lastFov(i + 1);
            keyFov = a > 0 && b > 0 ? a + (b - a) * smooth(u) : Math.max(a, b);
        }
        if (keyFov > 0) fov = (float)keyFov;
        Vec3d d = target.subtract(eye);
        pose = new double[]{eye.x, eye.y, eye.z, Math.toDegrees(Math.atan2(-d.x, d.z)), -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z)))};
        if (phase == Phase.RECORD) {
            var at = net.minecraft.util.math.BlockPos.ofFloored(eye);
            if (client.world.getBlockState(at).isOpaqueFullCube(client.world, at)) ++buried;
        }
        return pose;
    }

    // The look target follows the player a little faster than the camera position does (lookTau).
    private static Vec3d lookPoint(int i) { Vec3d keep = refPos; refPos = refLook; try { return point(i, true); } finally { refPos = keep; } }
    private static Vec3d splineLook(int i, double u) { Vec3d keep = refPos; refPos = refLook; try { return spline(i, u, true); } finally { refPos = keep; } }
    private static double lastFov(int i) { for (int j = i; j >= 0; --j) if (shot.keys.get(j).fov() > 0) return shot.keys.get(j).fov(); return 0; }

    /** GameRenderer mixin: the world's field of view in degrees, 0 for the game's. */
    static float fov() { return ENABLED && phase != Phase.IDLE && phase != Phase.SETUP ? fov : 0; }

    // ---- capture

    private static void begin(MinecraftClient client) throws IOException {
        Path out = root.resolve("out").resolve(shot.name);
        Files.createDirectories(out);
        var fb = client.getFramebuffer();
        int w = fb.textureWidth, h = fb.textureHeight;
        csv = new StringBuilder("frame,time,gpu_ms,wall_ms,internal_width,internal_height,exposure,player_x,player_y,player_z,cam_x,cam_y,cam_z,cam_yaw,cam_pitch,transport,reference_spp\n");
        gpuTimes.clear(); wallTimes.clear(); buried = 0;
        if (shot.video) {
            encoder = new FilmEncoder(FFMPEG, out.resolve(shot.name + ".mkv"), w, h, CLOCK_FPS, shot.frames);
            pixels = MemoryUtil.memAlloc(encoder.frameBytes());
        }
        log(shot.name + ": recording " + shot.frames + " frames at " + w + "x" + h + ", exposure " + (CameraFrame.manual > 0 ? "locked " + CameraFrame.manual : "automatic"));
    }

    private static void capture(MinecraftClient client, double wallMs) throws IOException {
        var fb = client.getFramebuffer();
        if (shot.video) {
            encoder.checkFrame(fb.textureWidth, fb.textureHeight);
            int old = glGetInteger(GL_TEXTURE_BINDING_2D);
            try (var transfer = new GlState.Pixels()) {
                glBindTexture(GL_TEXTURE_2D, fb.getColorAttachment());
                pixels.clear();
                glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            } finally {
                glBindTexture(GL_TEXTURE_2D, old);
            }
            encoder.write(pixels);
        }
        if (shot.png && frameIndex % shot.every == 0) {
            try (NativeImage image = ScreenshotRecorder.takeScreenshot(fb)) {
                image.writeTo(root.resolve("out").resolve(shot.name).resolve(String.format(Locale.ROOT, "f-%05d.png", frameIndex)));
            }
        }
        double gpu = SpectralClient.lastFrameGpuMs();
        gpuTimes.add(gpu); wallTimes.add(wallMs);
        ClientPlayerEntity p = client.player;
        double[] c = pose != null ? pose : new double[5];
        csv.append(String.format(Locale.ROOT, "%d,%.4f,%.3f,%.3f,%d,%d,%.6g,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.2f,%.2f,%d,%d%n", frameIndex, scriptTime, gpu, wallMs,
                SpectralClient.renderWidth(), SpectralClient.renderHeight(), SpectralClient.lastExposure(), p.getX(), p.getY(), p.getZ(), c[0], c[1], c[2], c[3], c[4], transport,
                (transport & 32) == 0 ? 0 : Math.round(NativeBridge.historyLength())));
    }

    private static void finish(MinecraftClient client) throws IOException {
        Path out = root.resolve("out").resolve(shot.name);
        String encoded = "";
        if (encoder != null) {
            try (var video = encoder) {
                video.finish();
                encoded = " ffmpeg_exit=0";
            } finally {
                encoder = null;
                releasePixels();
            }
        }
        Files.writeString(out.resolve("frames.csv"), csv);
        double[] gpu = gpuTimes.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double[] wall = wallTimes.stream().skip(1).mapToDouble(Double::doubleValue).sorted().toArray();
        var fb = client.getFramebuffer();
        String summary = String.format(Locale.ROOT,
                "shot=%s frames=%d fps=%d output=%dx%d internal=%dx%d bounces=%d flags=%d dlss=%d cache=%s transport=%d%n" +
                "gpu_p50_ms=%.2f gpu_p95_ms=%.2f gpu_max_ms=%.2f capture_wall_p50_ms=%.2f exposure=%.5g camera_in_block=%d denoiser=%s%s%n",
                shot.name, shot.frames, CLOCK_FPS, fb.textureWidth, fb.textureHeight, SpectralClient.renderWidth(), SpectralClient.renderHeight(),
                SpectralClient.bounces, SpectralClient.flags, SpectralClient.dlssQuality, SpectralClient.neuralCache, transport,
                percentile(gpu, .5), percentile(gpu, .95), percentile(gpu, 1), percentile(wall, .5), SpectralClient.lastExposure(), buried,
                SpectralClient.dlssStatus, encoded);
        Files.writeString(out.resolve("summary.txt"), summary);
        log(shot.name + ": done. " + summary.trim().replace("\n", " | ").replace("\r", ""));
        close(false);
    }

    private static double percentile(double[] sorted, double q) {
        return sorted.length == 0 ? 0 : sorted[Math.clamp((int)Math.ceil(q * sorted.length) - 1, 0, sorted.length - 1)];
    }

    private static void releasePixels() {
        if (pixels != null) {
            MemoryUtil.memFree(pixels);
            pixels = null;
        }
    }

    private static void abort() {
        if (encoder != null) {
            try { encoder.close(); } catch (IOException e) { log("encoder cleanup failed: " + e); }
            encoder = null;
        }
        releasePixels();
        try { if (shot != null) close(true); } catch (IOException e) { log("cannot archive failed take: " + e); }
    }

    /** The script leaves the inbox whether the shot worked or not: a broken one must not run again and again. */
    private static void close(boolean failed) throws IOException {
        release();
        waitingSince = 0;
        path.clear(); timelapse = 0; tickCommand = null; flights.clear();
        Path file = shot.file;
        shot = null; phase = Phase.IDLE; pose = null;
        sampling = null;
        if (previousReference != null) {
            SpectralClient.reference = previousReference;
            previousReference = null;
        }
        layer = null;
        volumes = bubbleVolumes = null;
        bubbles = null;
        coating = null;
        Files.move(file, root.resolve("done").resolve(file.getFileName() + (failed ? ".failed" : "")), StandardCopyOption.REPLACE_EXISTING);
    }
}
