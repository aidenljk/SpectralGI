package dev.spectralgi;

final class Settings {
    static int integer(String name, int fallback, int min, int max) {
        return Math.clamp(Integer.getInteger("spectralgi." + name, fallback), min, max);
    }

    static float number(String name, float fallback, float min, float max) {
        try {
            float n = Float.parseFloat(System.getProperty("spectralgi." + name, Float.toString(fallback)));
            return Float.isFinite(n) ? Math.clamp(n, min, max) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
