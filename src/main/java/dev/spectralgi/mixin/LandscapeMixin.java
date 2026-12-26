package dev.spectralgi.mixin;

import dev.spectralgi.Scene;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Observe edits at the client world, before terrain meshing. Rebuilding a
 * mesh is optional for distant or hidden chunks and can take several frames. */
@Mixin(ClientWorld.class)
abstract class LandscapeMixin {
    @Inject(method = "method_16109", at = @At("HEAD"), remap = false)
    private void spectralgi$edit(BlockPos pos, BlockState before, BlockState after, CallbackInfo ci) {
        if (before != after)
            Scene.terrainChanged((ClientWorld)(Object)this,pos.getX() >> 4,pos.getZ() >> 4,false);
    }

    // ClientChunkManager calls resetChunkColor after replacing a full chunk.
    @Inject(method = "method_23782", at = @At("TAIL"), remap = false)
    private void spectralgi$packet(ChunkPos pos, CallbackInfo ci) {
        Scene.terrainChanged((ClientWorld)(Object)this,pos.x,pos.z,true);
    }
}
