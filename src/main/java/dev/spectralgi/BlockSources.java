package dev.spectralgi;

import com.google.gson.stream.JsonReader;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.MinecraftClient;
import net.minecraft.resource.Resource;
import net.minecraft.resource.ResourceManager;
import net.minecraft.util.Identifier;
import org.slf4j.LoggerFactory;

/** Directory discovery only. The resource manager must still expose every raw PNG to PbrAtlas. */
public final class BlockSources {
    private BlockSources() {}

    public static Map<Identifier,Resource> stitch(ResourceManager manager,Map<Identifier,Resource> input) {
        var bases=albedos(manager,input);
        try {
            return DetailSources.stitch(bases);
        } catch(RuntimeException | LinkageError error) {
            LoggerFactory.getLogger("SpectralGI").warn("Keeping ordinary block sprites",error);
            return bases;
        }
    }

    public static Map<Identifier, Resource> albedos(ResourceManager manager, Map<Identifier, Resource> input) {
        if (Boolean.getBoolean("spectralgi.keepCompanions")) return input;
        var log = LoggerFactory.getLogger("SpectralGI");
        try {
            var candidates = new HashMap<String, Identifier>();
            var stock = MinecraftClient.getInstance().getDefaultResourcePack();
            for (var entry : input.entrySet()) {
                var normal = entry.getKey();
                String path = normal.getPath();
                if (!path.startsWith("textures/block/") || !path.endsWith("_n.png")) continue;
                String base = path.substring(0, path.length() - 6);
                if (!input.containsKey(normal.withPath(base + ".png"))) continue;
                var spec = normal.withPath(base + "_s.png");
                Resource reflectance = input.get(spec);
                // One suffix alone may be a direction or an identifier from another mod.
                if (reflectance == null || reflectance.getPack() == stock || entry.getValue().getPack() == stock)
                    continue;
                String sprite = normal.getNamespace() + ":" + base.substring("textures/".length());
                candidates.put(sprite + "_s", spec);
                candidates.put(sprite + "_n", normal);
            }
            if (candidates.isEmpty()) return input;
            // Keep a map that is itself used as a sprite. Scan model strings, including parents,
            // item overrides and custom fields. Built-in assets cannot name third-party sprites.
            for (var model : manager.findResources("models", id -> id.getPath().endsWith(".json")).values()) {
                if (model.getPack() == stock) continue;
                try (var reader = new JsonReader(model.getReader())) {
                    reader.setLenient(true);
                    protectReferences(reader, candidates);
                }
                if (candidates.isEmpty()) return input;
            }
            var result = new LinkedHashMap<>(input);
            candidates.values().forEach(result::remove);
            log.info("Block atlas: {} companion maps read directly by SpectralGI", input.size() - result.size());
            return result;
        } catch (IOException | RuntimeException | LinkageError error) {
            log.warn("Leaving block atlas sources intact after resource inspection failed", error);
            return input;
        }
    }

    private static void protectReferences(JsonReader reader, Map<String, Identifier> candidates) throws IOException {
        while (true) {
            switch (reader.peek()) {
                case BEGIN_OBJECT -> reader.beginObject();
                case END_OBJECT -> reader.endObject();
                case BEGIN_ARRAY -> reader.beginArray();
                case END_ARRAY -> reader.endArray();
                case NAME -> reader.nextName();
                case STRING -> {
                    String value = reader.nextString();
                    if (value.endsWith("_s") || value.endsWith("_n"))
                        candidates.remove(value.indexOf(':') < 0 ? "minecraft:" + value : value);
                }
                case END_DOCUMENT -> { return; }
                default -> reader.skipValue();
            }
        }
    }
}
