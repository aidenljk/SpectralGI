package dev.spectralgi.mixin;

import java.util.List;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.WeightedBakedModel;
import net.minecraft.util.collection.Weighted;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Access every child, even one with weight 1 in a 1000:1 choice. */
@Mixin(WeightedBakedModel.class)
public interface ModelChoices {
    @Accessor(value = "field_5434", remap = false)
    List<Weighted.Present<BakedModel>> spectralgi$choices();
}
