package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.entity.EntityRenderDispatcher;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.Entity;
import net.minecraft.world.WorldView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** While the scene is path traced, vanilla's flat blob shadows under entities are not drawn. */
@Mixin(EntityRenderDispatcher.class)
abstract class ShadowMixin {
    @Inject(method = "method_23166", at = @At("HEAD"), cancellable = true, remap = false)
    private static void spectralgi$noBlobShadow(MatrixStack matrices, VertexConsumerProvider consumers, Entity entity,
                                                float opacity, float tickDelta, WorldView world, float radius, CallbackInfo ci) {
        if (SpectralClient.tracing()) ci.cancel();
    }
}
