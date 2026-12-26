package dev.spectralgi.mixin;

import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Read the stitched sprite's level-zero pixels on the atlas upload thread. */
@Mixin(SpriteContents.class)
public interface SpriteImage {
    @Accessor(value = "field_40539", remap = false)
    NativeImage spectralgi$image();
}
