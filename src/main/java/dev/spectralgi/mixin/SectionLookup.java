package dev.spectralgi.mixin;

import net.minecraft.client.render.BuiltChunkStorage;
import net.minecraft.client.render.chunk.ChunkBuilder;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(BuiltChunkStorage.class)
public interface SectionLookup {
    @Invoker(value = "method_3323", remap = false)
    ChunkBuilder.BuiltChunk spectralgi$section(BlockPos origin);
}
