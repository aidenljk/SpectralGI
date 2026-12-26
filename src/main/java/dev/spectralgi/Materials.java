package dev.spectralgi;

import dev.spectralgi.api.LeafOptics;
import java.util.Arrays;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteLoader;

final class Materials {
    private final int width, height;
    private final int[] byPixel;
    final TorchCapture torches;

    Materials(SpriteLoader.StitchResult atlas, PbrAtlas maps) {
        torches = maps == null ? null : maps.torches;
        width = atlas.width();
        height = atlas.height();
        byPixel = new int[width * height];
        for (var entry : atlas.regions().entrySet()) {
            String path = entry.getKey().getPath();
            String name = path.substring(path.lastIndexOf('/') + 1);
            int kind = BlockMaterial.sprite(BlockMaterial.classify(name), maps != null && maps.emits(entry.getKey()),
                    maps == null ? MaterialMap.diffusionProfile(name) : maps.diffusion(entry.getKey(), name),
                    maps == null ? MaterialMap.finish(name, false) : maps.finish(entry.getKey()),
                    maps == null ? PigmentMap.vanilla(entry.getKey().toString()) : maps.pigment(entry.getKey()),
                    maps == null ? LeafOptics.vanilla(entry.getKey().toString()) : maps.leafOptics(entry.getKey()));
            if (kind == 0) continue;
            Sprite sprite = entry.getValue();
            int x = sprite.getX(), y = sprite.getY();
            int endX = Math.min(width, x + sprite.getContents().getWidth());
            int endY = Math.min(height, y + sprite.getContents().getHeight());
            for (int row = y; row < endY; ++row)
                Arrays.fill(byPixel, row * width + x, row * width + endX, kind);
        }
    }

    int at(float u, float v, int defaultKind) {
        int x = Math.clamp((int)(u * width), 0, width - 1);
        int y = Math.clamp((int)(v * height), 0, height - 1);
        int m = byPixel[y * width + x];
        return BlockMaterial.resolve(m, defaultKind);
    }
}
