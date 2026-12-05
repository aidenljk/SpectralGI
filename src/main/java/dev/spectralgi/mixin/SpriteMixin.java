package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** SpriteContents.upload(x, y, skipPixels, skipRows, images): every frame an animated sprite uploads into its atlas. */
@Mixin(SpriteContents.class)
abstract class SpriteMixin {
    @Inject(method = "method_45811", at = @At("HEAD"), remap = false)
    private void spectralgi$frame(int x, int y, int unpackSkipPixels, int unpackSkipRows, NativeImage[] images, CallbackInfo ci) {
        SpectralClient.spriteFrame((SpriteContents)(Object)this, x, y, unpackSkipPixels, unpackSkipRows, images);
    }
}
