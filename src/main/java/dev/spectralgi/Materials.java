package dev.spectralgi;

import java.util.Arrays;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteLoader;
import net.minecraft.util.DyeColor;

final class Materials {
    private final int width, height;
    private final int[] byPixel;

    Materials(SpriteLoader.StitchResult atlas) {
        width = atlas.width();
        height = atlas.height();
        byPixel = new int[width * height];
        for (var entry : atlas.regions().entrySet()) {
            String path = entry.getKey().getPath();
            int kind = classify(path.substring(path.lastIndexOf('/') + 1));
            if (kind == 0) continue;
            Sprite sprite = entry.getValue();
            int x = sprite.getX(), y = sprite.getY();
            int endX = Math.min(width, x + sprite.getContents().getWidth());
            int endY = Math.min(height, y + sprite.getContents().getHeight());
            for (int row = y; row < endY; ++row)
                Arrays.fill(byPixel, row * width + x, row * width + endX, kind);
        }
    }

    private static int classify(String name) {
        if (name.startsWith("water_")) return 3;
        if (name.equals("glass") || name.equals("glass_pane_top")) return 1;
        if (name.equals("tinted_glass")) return 0x53505e02;
        int marker = name.indexOf("_stained_glass");
        if (marker > 0) {
            DyeColor color = DyeColor.byName(name.substring(0, marker), DyeColor.WHITE);
            return ((color.getEntityColor() & 0xffffff) << 8) | 2;
        }
        if (name.equals("glowstone") || name.equals("sea_lantern") || name.equals("lantern")
                || name.equals("soul_lantern") || name.equals("shroomlight")
                || name.equals("redstone_lamp_on") || name.endsWith("_froglight_top")
                || name.endsWith("_froglight_side") || name.startsWith("lava_")
                || name.equals("torch") || name.equals("soul_torch") || name.equals("end_rod"))
            return 5;
        return 0;
    }

    int at(float u, float v, int defaultKind) {
        int x = Math.clamp((int)(u * width), 0, width - 1);
        int y = Math.clamp((int)(v * height), 0, height - 1);
        int m = byPixel[y * width + x];
        return m == 0 ? defaultKind : m;
    }
}
