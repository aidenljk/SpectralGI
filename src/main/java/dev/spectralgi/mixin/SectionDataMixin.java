package dev.spectralgi.mixin;

import dev.spectralgi.SectionMesh;
import net.minecraft.client.render.chunk.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ChunkBuilder.ChunkData.class)
abstract class SectionDataMixin implements SectionMesh.Owner {
    @Unique private final SectionMesh spectralgi$geometry = new SectionMesh();
    @Override public SectionMesh spectralgi$mesh() { return spectralgi$geometry; }
}
