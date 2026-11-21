package dev.spectralgi.mixin;

import dev.spectralgi.Scene;
import net.minecraft.client.render.chunk.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkBuilder.BuiltChunk.class)
abstract class BuiltChunkMixin {
    @Unique private final long spectralgi$epoch = Scene.epoch;

    @Inject(method = "method_60908", at = @At("RETURN"), remap = false)
    private void spectralgi$commit(ChunkBuilder.ChunkData data, CallbackInfo ci) {
        Scene.publish(spectralgi$epoch, ((ChunkBuilder.BuiltChunk)(Object)this).getOrigin(), data);
    }

    @Inject(method = "method_3675", at = @At("HEAD"), remap = false)
    private void spectralgi$evict(CallbackInfo ci) {
        Scene.publish(spectralgi$epoch, ((ChunkBuilder.BuiltChunk)(Object)this).getOrigin(), null);
    }
}
