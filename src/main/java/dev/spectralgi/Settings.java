package dev.spectralgi;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Settings from config/spectralgi.properties (written by the in-game screen); -Dspectralgi.* overrides. */
final class Settings {
    private static final Path FILE = Path.of("config", "spectralgi.properties");
    private static final Properties stored = new Properties();
    static {
        try (Reader in = Files.newBufferedReader(FILE)) { stored.load(in); } catch (IOException ignored) {}
    }

    private static String raw(String name) {
        String value = System.getProperty("spectralgi." + name);
        return value != null ? value : stored.getProperty(name);
    }

    static int integer(String name, int fallback, int min, int max) {
        try {
            String value = raw(name);
            return Math.clamp(value == null ? fallback : Integer.parseInt(value.trim()), min, max);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static float number(String name, float fallback, float min, float max) {
        try {
            String value = raw(name);
            float n = value == null ? fallback : Float.parseFloat(value.trim());
            return Float.isFinite(n) ? Math.clamp(n, min, max) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static boolean flag(String name, boolean fallback) {
        String value = raw(name);
        return value == null ? fallback : Boolean.parseBoolean(value.trim());
    }

    static boolean has(String name) { return raw(name) != null; }

    static void put(String name, Object value) { stored.setProperty(name, String.valueOf(value)); }

    static void remove(String name) { stored.remove(name); }

    private static final Path OFFLINE = Path.of("config", "spectralgi-offline.properties");

    /** Offline render defaults (edited in OfflineSettingsScreen), used for new photo and cinema jobs. */
    static OfflineSettings offlineDefaults() {
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(OFFLINE)) { p.load(in); } catch (IOException ignored) { return OfflineSettings.photo(); }
        try {
            OfflineSettings s = OfflineSettings.load(p);
            // Older defaults used NONE for both, or OIDN for stills and temporal for cinema.
            if (s.denoiser == OfflineSettings.Denoiser.NONE) s.movieDenoiser = s.denoiser;
            try { s.movieDenoiser = OfflineSettings.Denoiser.valueOf(p.getProperty("movieDenoiser", s.movieDenoiser.name())); }
            catch (IllegalArgumentException ignored) {}
            return s;
        } catch (IllegalArgumentException e) {
            SpectralClient.LOG.warn("Invalid offline defaults in {}", OFFLINE, e);
            return OfflineSettings.photo();
        }
    }

    static OfflineSettings movieDefaults() {
        OfflineSettings s = offlineDefaults();
        s.denoiser = s.movieDenoiser;
        return s;
    }

    static void saveOfflineDefaults(OfflineSettings s) {
        try {
            Files.createDirectories(OFFLINE.getParent());
            Properties p = s.save();
            p.setProperty("movieDenoiser", s.movieDenoiser.name());
            try (Writer out = Files.newBufferedWriter(OFFLINE)) { p.store(out, "Spectral GI offline defaults"); }
        } catch (IOException e) {
            SpectralClient.LOG.warn("Could not save {}", OFFLINE, e);
        }
    }

    static String text(String name, String fallback) {
        String value = raw(name);
        return value == null ? fallback : value;
    }

    static void save() {
        try {
            Files.createDirectories(FILE.getParent());
            try (Writer out = Files.newBufferedWriter(FILE)) { stored.store(out, "Spectral GI"); }
        } catch (IOException e) {
            SpectralClient.LOG.warn("Could not save {}", FILE, e);
        }
    }
}
