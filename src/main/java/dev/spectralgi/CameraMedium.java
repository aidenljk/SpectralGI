package dev.spectralgi;

/** Kept apart from SceneSnapshot so loading snapshots needs no game classes (headless tools). */
final class CameraMedium {
    private CameraMedium() {}

    /** Medium the camera is in: water with its biome tint (as the water quads carry it), glass or ice. */
    static int current() {
        var client = net.minecraft.client.MinecraftClient.getInstance();
        if (client.world == null || client.gameRenderer == null) return 0;
        var cam = client.gameRenderer.getCamera();
        var pos = net.minecraft.util.math.BlockPos.ofFloored(cam.getPos());
        if (cam.getSubmersionType() == net.minecraft.block.enums.CameraSubmersionType.WATER)
            return 3 | (net.minecraft.client.color.world.BiomeColors.getWaterColor(client.world, pos) & 0xFFFFFF) << 8;
        var state = client.world.getBlockState(pos);
        if (state.isAir()) return 0;
        String id = net.minecraft.registry.Registries.BLOCK.getId(state.getBlock()).getPath();
        int m = BlockMaterial.classify(id);
        int kind = m & 255;
        return kind == 1 || kind == 2 || kind == 6 ? m : 0;
    }

}
