package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.chunk.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(WorldRenderer.class)
abstract class VanillaLayerMixin {
    @Redirect(method = "method_3251", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/class_846$class_849;method_3641(Lnet/minecraft/class_1921;)Z"), remap = false)
    private boolean spectralgi$skipTracedTranslucency(ChunkBuilder.ChunkData data, RenderLayer layer) {
        return data.isEmpty(layer) || (layer == RenderLayer.getTranslucent() && SpectralClient.traced(data));
    }
}
