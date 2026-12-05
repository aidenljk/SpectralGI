package dev.spectralgi;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

/**
 * The mod's translations (assets/spectralgi/lang/*.json in the jar). Without Fabric API the game does not load
 * mod assets as a resource pack, so the strings are read here for the client's current language (en_us fallback).
 */
public final class Lang {
    private static String loaded = "";
    private static Map<String, String> table = new HashMap<>(), fallback;

    private Lang() {}

    private static Map<String, String> read(String code) {
        Map<String, String> map = new HashMap<>();
        try (InputStream in = Lang.class.getResourceAsStream("/assets/spectralgi/lang/" + code + ".json")) {
            if (in == null) return map;
            JsonObject json = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            for (var e : json.entrySet()) map.put(e.getKey(), e.getValue().getAsString());
        } catch (Exception ignored) {}
        return map;
    }

    public static synchronized String get(String key, Object... args) {
        if (fallback == null) fallback = read("en_us");
        String code = "en_us";
        try { code = MinecraftClient.getInstance().getLanguageManager().getLanguage(); } catch (RuntimeException ignored) {}
        if (!code.equals(loaded)) {
            table = read(code);
            // other Chinese locales (zh_tw, zh_hk, lzh) read the Simplified Chinese table rather than English
            if (table.isEmpty() && (code.startsWith("zh") || code.equals("lzh"))) table = read("zh_cn");
            loaded = code;
        }
        String pattern = table.getOrDefault(key, fallback.getOrDefault(key, key));
        Object[] plain = new Object[args.length];
        for (int i = 0; i < args.length; ++i) plain[i] = args[i] instanceof Text t ? t.getString() : args[i];
        try { return String.format(pattern, plain); } catch (RuntimeException e) { return pattern; }
    }

    /** The English text whatever the game language (log lines built from the same keys as the interface). */
    public static synchronized String english(String key, Object... args) {
        if (fallback == null) fallback = read("en_us");
        String pattern = fallback.getOrDefault(key, key);
        try { return String.format(pattern, args); } catch (RuntimeException e) { return pattern; }
    }

    public static Text text(String key, Object... args) { return Text.literal(get(key, args)); }
}
