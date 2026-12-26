package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderDispatcher;
import net.minecraft.client.util.math.MatrixStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The dispatcher is shared by vanilla and Sodium. Item renderers use a
 * separate method. Leave every unclaimed block to the original renderer. */
@Mixin(BlockEntityRenderDispatcher.class)
abstract class BlockModelMixin {
    @Inject(method = "method_3555", at = @At("HEAD"), cancellable = true, remap = false)
    private void spectralgi$worldModel(BlockEntity block, float tick, MatrixStack matrices,
                                        VertexConsumerProvider consumers, CallbackInfo ci) {
        if (SpectralClient.blockEntityTraced(block)) ci.cancel();
    }
}
