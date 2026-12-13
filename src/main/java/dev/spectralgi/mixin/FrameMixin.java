package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
abstract class FrameMixin {
    @Inject(method = "method_3192", at = @At("RETURN"), remap = false)
    private void spectralgi$qa(CallbackInfo ci) { SpectralClient.frameEnd(); }

    // end of GameRenderer.renderWorld (world, entities, hand; the HUD comes after): the shader pack's post-processing
    @Inject(method = "method_3188", at = @At("RETURN"), remap = false)
    private void spectralgi$post(CallbackInfo ci) { dev.spectralgi.ShaderPost.frame(); }

    // GameRenderer.getFov: a film capture sets the world's field of view (the hand keeps the game's)
    @Inject(method = "method_3196", at = @At("RETURN"), cancellable = true, remap = false)
    private void spectralgi$fov(Camera camera, float tickDelta, boolean changingFov, CallbackInfoReturnable<Double> cir) {
        float fov = SpectralClient.filmFov();
        if (fov > 0 && changingFov) cir.setReturnValue((double)fov);
    }

    @Inject(method = "close", at = @At("HEAD"), remap = false)
    private void spectralgi$close(CallbackInfo ci) { SpectralClient.close(); }
}
