package dev.spectralgi.mixin;

import dev.spectralgi.SpectralClient;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.texture.SpriteLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SpriteAtlasTexture.class)
abstract class AtlasMixin {
    @Inject(method = "method_45848", at = @At("RETURN"), remap = false)
    private void spectralgi$atlas(SpriteLoader.StitchResult result, CallbackInfo ci) {
        SpriteAtlasTexture atlas = (SpriteAtlasTexture)(Object)this;
        if (SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE.equals(atlas.getId()))
            SpectralClient.atlasReady(atlas, result);
    }
}
