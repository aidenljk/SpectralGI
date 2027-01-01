package dev.spectralgi.mixin;

import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.MultipartBakedModel;
import org.apache.commons.lang3.tuple.Pair;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Include weighted children nested inside per-state selectors. */
@Mixin(MultipartBakedModel.class)
public interface ModelParts {
    @Accessor(value = "field_5427", remap = false)
    List<Pair<Predicate<BlockState>, BakedModel>> spectralgi$parts();
}
