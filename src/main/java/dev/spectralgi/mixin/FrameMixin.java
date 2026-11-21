package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class FrameMixin {
    @Inject(method = "method_3192", at = @At("RETURN"), remap = false)
    private void spectralgi$qa(CallbackInfo ci) { SpectralClient.frameEnd(); }

    @Inject(method = "close", at = @At("HEAD"), remap = false)
    private void spectralgi$close(CallbackInfo ci) { SpectralClient.close(); }
}
