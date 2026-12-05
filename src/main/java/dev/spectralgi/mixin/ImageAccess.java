package dev.spectralgi.mixin;

import net.minecraft.client.texture.NativeImage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** NativeImage.pointer: the pixel memory (RGBA bytes, row 0 first) of a sprite frame, copied without per-pixel calls. */
@Mixin(NativeImage.class)
public interface ImageAccess {
    @Accessor(value = "field_4988", remap = false)
    long spectralgi$pointer();
}
