package dev.spectralgi;

import net.minecraft.client.MinecraftClient;

/**
 * QA only (-Dspectralgi.qaEntities=true; meant for a throw-away copy of a test world and game directory, it runs
 * server commands): two mobs in front of the player (NoAI), F9 photos with and without a torch in the main hand,
 * then a short recording in which a torch is taken up and a cow (a new texture) appears and disappears, queued as a
 * cinema job.
 * Render the queue afterwards from the title screen (-Menu -Dspectralgi.qaTitleQueue=true).
 */
final class EntityQa {
    private EntityQa() {}
    static final boolean ENABLED = Boolean.getBoolean("spectralgi.qaEntities");
    private static int frame;

    private static void command(MinecraftClient client, String command) {
        var server = client.getServer();
        if (server == null) { SpectralClient.LOG.warn("QA entities: no integrated server for '{}'", command); return; }
        server.execute(() -> server.getCommandManager().executeWithPrefix(server.getCommandSource(), command));
        SpectralClient.LOG.info("QA entities: {}", command);
    }

    // -Dspectralgi.qaHoldTorch=true: mobs + a torch in hand, kept (real-time screenshots by the -Qa harness)
    private static final boolean HOLD = Boolean.getBoolean("spectralgi.qaHoldTorch");

    static void frame(MinecraftClient client) {
        if (!ENABLED || client.currentScreen != null || client.player == null) return;
        if (HOLD) {
            if (++frame == 60) command(client, "execute as @p at @s positioned over motion_blocking_no_leaves run tp @s ~ ~ ~");
            // -Dspectralgi.qaPitch=deg: look down (the floor around the first-person player)
            if (frame == 70 && System.getProperty("spectralgi.qaPitch") != null)
                command(client, "execute as @p at @s run tp @s ~ ~ ~ ~ " + Float.parseFloat(System.getProperty("spectralgi.qaPitch")));
            if (frame == 80) {
                command(client, "execute as @p at @s run summon minecraft:pig ^ ^ ^3 {NoAI:1b,Tags:[\"sgqa\"]}");
                command(client, "execute as @p at @s run summon minecraft:villager ^1.6 ^ ^4.5 {NoAI:1b,Tags:[\"sgqa\"]}");
                command(client, "item replace entity @p weapon.mainhand with minecraft:" + System.getProperty("spectralgi.qaHeld", "torch"));
            }
            return;
        }
        switch (++frame) {
            case 80 -> {
                command(client, "item replace entity @p weapon.mainhand with minecraft:air");
                command(client, "execute as @p at @s run summon minecraft:pig ^ ^ ^3 {NoAI:1b,Tags:[\"sgqa\"]}");
                command(client, "execute as @p at @s run summon minecraft:villager ^1.6 ^ ^4.5 {NoAI:1b,Tags:[\"sgqa\"]}");
            }
            case 160 -> { PhotoMode.capture(client); SpectralClient.LOG.info("QA entities: photo without torch"); }
            case 180 -> command(client, "item replace entity @p weapon.mainhand with minecraft:torch");
            case 260 -> { PhotoMode.capture(client); SpectralClient.LOG.info("QA entities: photo with torch"); }
            case 280 -> command(client, "item replace entity @p weapon.mainhand with minecraft:air");
            case 300 -> CinemaScreen.toggleRecording(client);
            case 330 -> command(client, "item replace entity @p weapon.mainhand with minecraft:torch");
            // a cow: a texture first seen half-way through the recording (textures.bin.gz)
            case 360 -> command(client, "execute as @p at @s run summon minecraft:cow ^-1.5 ^ ^3 {NoAI:1b,Tags:[\"sgqa\",\"late\"]}");
            case 400 -> command(client, "kill @e[tag=late]");
            case 430 -> {
                CinemaScreen.toggleRecording(client);
                java.nio.file.Path rec = CinemaScreen.latestRecording();
                if (rec != null) {
                    RenderQueue.Job job = new RenderQueue.Job();
                    job.id = "qa-entities-" + rec.getFileName(); job.type = "cinema"; job.scene = rec;
                    job.settings = Settings.offlineDefaults();
                    job.settings.width = 320; job.settings.height = 200; job.settings.samples = 32; job.settings.fps = 10;
                    job.settings.denoiser = OfflineSettings.Denoiser.NONE;
                    RenderQueue.add(job);
                    SpectralClient.LOG.info("QA entities: queued {} from {}", job.id, rec);
                }
            }
            case 440 -> { command(client, "item replace entity @p weapon.mainhand with minecraft:air"); command(client, "kill @e[tag=sgqa]"); }
            default -> {}
        }
    }
}
