package dev.spectralgi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Parse a .shot file without starting the game or executing commands. */
final class FilmScript {
    private FilmScript() {}

    record Setup(String verb, String text, Arrival arrival) {
        Setup(String verb, String text) { this(verb, text, null); }

        static Setup waitFor(String dimension, String x, String z, int radius) {
            return new Setup("loaded", dimension + " " + x + " " + z,
                    new Arrival(dimension, (int)Math.floor(number(x)) >> 4, (int)Math.floor(number(z)) >> 4, radius));
        }
    }

    /** Commands after a teleport can span both sides of the chunk seam. */
    record Arrival(String dimension, int x, int z, int radius) {
        boolean ready(String actual, java.util.function.BiPredicate<Integer, Integer> loaded) {
            if (!dimension.equals(actual)) return false;
            for (int a = x - radius; a <= x + radius; a++)
                for (int b = z - radius; b <= z + radius; b++)
                    if (!loaded.test(a, b)) return false;
            return true;
        }
    }

    private static boolean relative(String text) {
        return text.startsWith("~") || text.startsWith("^");
    }

    record Spec(char kind, double a, double b, double c) {}
    record Key(double t, Spec pos, Spec look, double fov, boolean ease) {}
    record Action(double t, String verb, String rest) {}
    record Snapshot(double t, String name, int radius) {
        boolean due(double renderedTime, boolean recording) {
            // With zero preroll the warmup and frame 0 have the same
            // timestamp. A time-zero still belongs to the recorded frame.
            return (recording || t < 0) && t <= renderedTime + 1e-9;
        }
    }

    /**
     * Count stability and queue drain are distinct. A single off-screen
     * rebuild (a growing plant, for example) must finish before rolling,
     * but it doesn't mean that the camera moved to a new chunk.
     */
    static final class Settle {
        private long start, stableSince;
        private int previous;

        void reset(long now) {
            start = stableSince = now;
            previous = -1;
        }

        boolean ready(long now, double seconds, int count, boolean busy, boolean streaming) {
            if (count != previous || streaming || count == 0) {
                previous = count;
                stableSince = now;
            }
            return count > 0 && !busy && !streaming && (now - stableSince) * 1e-9 >= seconds &&
                    (now - start) * 1e-9 >= seconds + 1;
        }

        boolean timedOut(long now) { return now - start >= 120_000_000_000L; }
    }

    String name; Path file;
    int frames = 1, every = 1;
    boolean video, png, outSet;
    double preroll = 2, settle = 2, posTau = .25, lookTau = .12, yawTau = .6, speed = 1;
    final List<Setup> setup = new ArrayList<>();
    final List<Action> actions = new ArrayList<>();
    final List<Snapshot> snapshots = new ArrayList<>();
    final List<Key> keys = new ArrayList<>();

    static FilmScript parse(Path file, int fps) throws IOException {
        FilmScript s = new FilmScript();
        s.file = file;
        s.name = file.getFileName().toString().replaceFirst("\\.shot$", "");
        int number = 0;
        String weather = "clear", dimension = "minecraft:overworld";
        for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            ++number;
            if (number == 1 && raw.startsWith("\ufeff")) raw = raw.substring(1);
            int hash = comment(raw);
            String line = (hash >= 0 ? raw.substring(0, hash) : raw).trim();
            if (line.isEmpty()) continue;
            String[] f = line.split("\\s+");
            try {
                String in = "execute in " + dimension + " ";
                switch (f[0]) {
                    case "name" -> s.name = outputName(f[1]);
                    case "frames" -> s.frames = positive(f[1]);
                    case "fps" -> { if (Integer.parseInt(f[1]) != fps) throw new IllegalArgumentException("the clock runs at " + fps + " fps (-Dspectralgi.filmFps)"); }
                    case "every" -> s.every = positive(f[1]);
                    case "speed" -> s.speed = Math.clamp(number(f[1]), .05, 8);
                    case "out" -> {
                        switch (f[1]) {
                            case "video", "png", "both", "none" -> {
                                s.video = f[1].equals("video") || f[1].equals("both");
                                s.png = f[1].equals("png") || f[1].equals("both");
                                s.outSet = true;
                            }
                            default -> throw new IllegalArgumentException("unknown output " + f[1]);
                        }
                    }
                    case "preroll" -> s.preroll = seconds(f[1]);
                    case "settle" -> s.settle = seconds(f[1]);
                    case "smooth" -> { s.posTau = number(f[1]); s.lookTau = number(f[2]); s.yawTau = number(f[3]); }
                    case "set", "run" -> {
                        if (f[0].equals("set")) validateSetting(f, 1);
                        s.setup.add(new Setup(f[0], rest(line, 1)));
                    }
                    case "time" -> { s.setup.add(new Setup("run", "gamerule doDaylightCycle false")); s.setup.add(new Setup("run", "time set " + f[1])); }
                    case "weather" -> weather = f[1];
                    case "dimension" -> dimension = f[1].contains(":") ? f[1] : "minecraft:" + f[1];
                    case "player" -> {
                        s.setup.add(new Setup("run", in + "run tp @s " + rest(line, 1)));
                        if (f.length >= 4 && !relative(f[1]) && !relative(f[3]))
                            s.setup.add(Setup.waitFor(dimension, f[1], f[3], 1));
                    }
                    case "loaded" -> {
                        if (f.length != 3) throw new IllegalArgumentException("expected loaded X Z");
                        s.setup.add(Setup.waitFor(dimension, f[1], f[2], 0));
                    }
                    case "wait" -> s.setup.add(new Setup("wait", Double.toString(seconds(f[1]))));
                    case "ground" -> {
                        String turn = f.length > 4 ? " " + f[3] + " " + f[4] : "";
                        s.setup.add(new Setup("run", in + "run tp @s " + f[1] + " 320 " + f[2] + turn));
                        s.setup.add(Setup.waitFor(dimension, f[1], f[2], 0));
                        s.setup.add(new Setup("run", in + "positioned " + f[1] + " 0 " + f[2] + " positioned over motion_blocking_no_leaves run tp @s ~ ~ ~" + turn));
                    }
                    case "at" -> {
                        double t = number(f[1]);
                        if (f[2].equals("snapshot")) {
                            int radius = f.length > 4 ? Integer.parseInt(f[4]) : 12;
                            if (radius < 0 || f.length > 5) throw new IllegalArgumentException("expected snapshot NAME [CHUNKS]");
                            s.snapshots.add(new Snapshot(t, outputName(f[3]), radius));
                        } else {
                            if (f[2].equals("set")) validateSetting(f, 3);
                            if (f[2].equals("find") && (f.length < 4 || f.length > 5 ||
                                    f.length == 5 && Integer.parseInt(f[4]) < 0))
                                throw new IllegalArgumentException("expected find BLOCK [RADIUS]");
                            if (f[2].equals("map") || f[2].equals("floor") || f[2].equals("caverns")) {
                                if (f.length > 4 || f.length == 4 && Integer.parseInt(f[3]) < 0)
                                    throw new IllegalArgumentException("expected " + f[2] + " [RADIUS]");
                            }
                            if (f[2].equals("models") && f.length != 3)
                                throw new IllegalArgumentException("expected models");
                            if (f[2].equals("entities") && (f.length > 4 || f.length == 4 && number(f[3]) < 0))
                                throw new IllegalArgumentException("expected entities [RANGE]");
                            s.actions.add(new Action(t, f[2], f.length > 3 ? rest(line, 3) : ""));
                        }
                    }
                    case "cam" -> s.keys.add(key(f));
                    default -> throw new IllegalArgumentException("unknown directive");
                }
            } catch (RuntimeException e) {
                throw new IOException(file.getFileName() + " line " + number + ": " + line + " (" + e + ")", e);
            }
        }
        try {
            outputName(s.name);
        } catch (IllegalArgumentException e) {
            throw new IOException(file.getFileName() + " (" + e.getMessage() + ")", e);
        }
        if (!s.outSet) { s.video = s.frames > 1; s.png = !s.video; }
        // a save keeps its weather: every shot states its own
        s.setup.add(0, new Setup("run", "weather " + weather));
        s.setup.add(0, new Setup("run", "gamerule doWeatherCycle false"));
        s.actions.sort(Comparator.comparingDouble(Action::t));
        s.snapshots.sort(Comparator.comparingDouble(Snapshot::t));
        s.keys.sort(Comparator.comparingDouble(Key::t));
        return s;
    }

    static float cloudIce(String text) {
        if (text.equals("off")) return -1;
        float f = Float.parseFloat(text);
        if (!(f >= 0 && f <= 1)) throw new IllegalArgumentException("expected cloudIce off or 0..1");
        return f;
    }

    static int traced(String value) {
        return switch (value) {
            case "all" -> EntityCapture.TRACE_ALL;
            case "player" -> EntityCapture.TRACE_PLAYER;
            case "boats" -> EntityCapture.TRACE_BOATS;
            case "none", "off" -> EntityCapture.TRACE_NONE;
            default -> throw new IllegalArgumentException("traced expects none, boats, player or all");
        };
    }

    private static void validateSetting(String[] tokens, int first) {
        if (tokens[first].equals("traced")) {
            if (tokens.length != first + 2) throw new IllegalArgumentException("expected one entity mode");
            traced(tokens[first + 1]);
        }
        if (tokens[first].equals("modellimit")) {
            if (tokens.length != first + 2) throw new IllegalArgumentException("expected one live block model limit");
            int limit = Integer.parseInt(tokens[first + 1]);
            if (limit < 0 || limit > 4096) throw new IllegalArgumentException("expected a model limit in 0..4096");
        }
        if ((tokens[first].equals("blockmodels") || tokens[first].equals("reference")) && (tokens.length != first + 2 ||
                !tokens[first + 1].matches("on|off|true|false|0|1")))
            throw new IllegalArgumentException("expected " + tokens[first] + " on or off");
        if (tokens[first].equals("bubbles")) {
            if (tokens.length != first + 2) throw new IllegalArgumentException("expected one bubbles setting");
            dev.spectralgi.api.BubbleField.parse(tokens[first + 1]);
        }
        if (tokens[first].equals("fogVolumes") || tokens[first].equals("bubbleVolumes")) {
            if (tokens.length != first + 2) throw new IllegalArgumentException("expected one " + tokens[first] + " setting");
            dev.spectralgi.api.FogVolume.parse(tokens[first + 1], 0, 0);
        }
        if (tokens[first].equals("snowCoating")) {
            if (tokens.length != first + 2) throw new IllegalArgumentException("expected one snowCoating setting");
            dev.spectralgi.api.SnowCoating.parse(tokens[first + 1]);
        }
        if (tokens[first].equals("heightFog")) {
            if (tokens.length != first + 2) throw new IllegalArgumentException("expected one heightFog setting");
            dev.spectralgi.api.HeightFog.parse(tokens[first + 1]);
        }
        if (tokens[first].equals("cloudIce")) {
            if (tokens.length != first + 2) throw new IllegalArgumentException("expected one cloudIce setting");
            cloudIce(tokens[first + 1]);
        }
        if (tokens[first].equals("spectrum")) {
            if (tokens.length != first + 2) throw new IllegalArgumentException("expected one spectrum setting");
            LiveTransport.parse(tokens[first + 1]);
        }
    }

    private static String outputName(String name) {
        if (name.isBlank() || name.endsWith(".") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 ||
                name.indexOf(':') >= 0 || Path.of(name).getNameCount() != 1)
            throw new IllegalArgumentException("expected a single output name");
        return name;
    }

    private static int positive(String text) {
        int n = Integer.parseInt(text);
        if (n < 1) throw new IllegalArgumentException("expected a positive count");
        return n;
    }

    private static double number(String text) {
        double n = Double.parseDouble(text);
        if (!Double.isFinite(n)) throw new IllegalArgumentException("expected a finite value");
        return n;
    }

    private static double seconds(String text) {
        double n = number(text);
        if (n < 0) throw new IllegalArgumentException("expected non-negative seconds");
        return n;
    }

    // Keep command tags and quoted colours. A standalone # starts a
    // trailing comment. At the beginning of a line it can touch text.
    private static int comment(String line) {
        char quote = 0;
        boolean blank = true;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\') ++i;
                else if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') quote = c;
            else if (c == '#' && (blank || i + 1 == line.length() || Character.isWhitespace(line.charAt(i + 1))))
                return i;
            blank &= Character.isWhitespace(c);
        }
        return -1;
    }

    /** The line from its n-th field on (commands keep their spacing). */
    private static String rest(String line, int n) {
        int at = 0;
        for (int i = 0; i < n; ++i) {
            while (at < line.length() && !Character.isWhitespace(line.charAt(at))) ++at;
            while (at < line.length() && Character.isWhitespace(line.charAt(at))) ++at;
        }
        return line.substring(at);
    }

    private static Key key(String[] f) {
        Spec pos = null, look = null;
        double fov = 0;
        boolean ease = false;
        for (int i = 2; i < f.length; ++i) {
            switch (f[i]) {
                case "pos" -> { pos = spec(f, i + 1); i += 4; }
                case "look" -> { look = spec(f, i + 1); i += 4; }
                case "fov" -> fov = number(f[++i]);
                case "ease" -> ease = true;
                default -> throw new IllegalArgumentException("cam: " + f[i]);
            }
        }
        if (pos == null) throw new IllegalArgumentException("cam needs pos");
        return new Key(number(f[1]), pos, look, fov, ease);
    }

    private static Spec spec(String[] f, int i) {
        char kind = f[i].charAt(0);
        if (f[i].length() != 1 || "wph".indexOf(kind) < 0) throw new IllegalArgumentException("position kind " + f[i]);
        return new Spec(kind, number(f[i + 1]), number(f[i + 2]), number(f[i + 3]));
    }
}
