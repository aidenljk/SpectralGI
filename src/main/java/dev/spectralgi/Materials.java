package dev.spectralgi;

import dev.spectralgi.api.LeafOptics;
import java.lang.ref.WeakReference;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteLoader;

final class Materials {
    private final MaterialIndex index;
    final TorchCapture torches;
    private WeakReference<ClientWorld> modelWorld = new WeakReference<>(null);
    private CanopyFaces models;

    // Atlas upload precedes publication of the baked models. Wait for
    // the first section, by which time the server block tags are live.
    CanopyFaces leafModels(MinecraftClient client) {
        if (models == null || modelWorld.get() != client.world) {
            models = CanopyModels.capture(client);
            modelWorld = new WeakReference<>(client.world);
        }
        return models;
    }

    Materials(SpriteLoader.StitchResult atlas, PbrAtlas maps) {
        torches = maps == null ? null : maps.torches;
        int width = atlas.width(), height = atlas.height();
        index = new MaterialIndex(width, height);
        for (var entry : atlas.regions().entrySet()) {
            String path = entry.getKey().getPath();
            String name = path.substring(path.lastIndexOf('/') + 1);
            int kind = BlockMaterial.sprite(BlockMaterial.classify(name), maps != null && maps.emits(entry.getKey()),
                    maps == null ? MaterialMap.diffusionProfile(name) : maps.diffusion(entry.getKey(), name),
                    maps == null ? MaterialMap.finish(name, false) : maps.finish(entry.getKey()),
                    maps == null ? PigmentMap.vanilla(entry.getKey().toString()) : maps.pigment(entry.getKey()),
                    maps == null ? LeafOptics.vanilla(entry.getKey().toString()) : maps.leafOptics(entry.getKey()));
            if (kind == 0) continue;
            if (maps != null && maps.mappedLeaves(entry.getKey())) kind = BlockMaterial.leafMap(kind);
            Sprite sprite = entry.getValue();
            int x = sprite.getX(), y = sprite.getY();
            int endX = Math.min(width, x + sprite.getContents().getWidth());
            int endY = Math.min(height, y + sprite.getContents().getHeight());
            index.fill(x, y, endX, endY, kind);
        }
    }

    int at(float u, float v, int defaultKind) {
        return BlockMaterial.resolve(index.at(u, v), defaultKind);
    }
}
