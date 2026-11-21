package dev.spectralgi.mixin;

import dev.spectralgi.SectionMesh;
import java.util.List;
import net.minecraft.client.render.BuiltBuffer;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.chunk.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.class_846$class_851$class_4578", remap = false)
abstract class RebuildMixin {
    // Vanilla schedules an upload for each finished render layer at this call.
    @Inject(method = "method_22788", at = @At("HEAD"), remap = false)
    private void spectralgi$capture(List<?> futures, ChunkBuilder.ChunkData data, RenderLayer layer,
                                    BuiltBuffer buffer, CallbackInfo ci) {
        ((SectionMesh.Owner)data).spectralgi$mesh().capture(layer, buffer);
    }
}
