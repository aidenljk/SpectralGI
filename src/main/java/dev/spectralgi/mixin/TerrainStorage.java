package dev.spectralgi.mixin;

import net.minecraft.client.render.BuiltChunkStorage;
import net.minecraft.client.render.WorldRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Vanilla's storage contains the sections outside the current viewport. */
@Mixin(WorldRenderer.class)
public interface TerrainStorage {
    @Accessor(value = "field_4112", remap = false)
    BuiltChunkStorage spectralgi$storage();
}
