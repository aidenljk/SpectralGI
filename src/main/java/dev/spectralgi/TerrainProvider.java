package dev.spectralgi;

import net.fabricmc.loader.api.FabricLoader;

/** Keep the optional adapter outside both the build classpath and the vanilla game's class graph. */
public final class TerrainProvider {
    private TerrainProvider() {}
    public static final String SODIUM = FabricLoader.getInstance().getModContainer("sodium")
            .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("");
    public static final boolean VANILLA = SODIUM.isEmpty();
    public static final boolean COMPACT = switch (SODIUM.split("\\+", 2)[0]) {
        case "0.6.13", "0.8.15" -> !Boolean.getBoolean("spectralgi.disableSodium");
        default -> false;
    };
}
