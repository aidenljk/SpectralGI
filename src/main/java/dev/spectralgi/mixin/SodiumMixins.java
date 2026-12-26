package dev.spectralgi.mixin;

import dev.spectralgi.SodiumCapture;
import dev.spectralgi.SodiumSecondary;
import dev.spectralgi.SpectralClient;
import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Map;
import net.minecraft.client.render.RenderLayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keep all Sodium-only mixins behind TerrainPlugin, with no references to optional class literals. */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput", remap = false)
abstract class SodiumOutputMixin implements SodiumCapture.Owner {
    @Unique private SodiumCapture.Result spectralgi$copy;
    @Inject(method = "<init>", at = @At("RETURN"))
    private void spectralgi$copy(CallbackInfo ci) { spectralgi$copy = SodiumCapture.capture(this); }
    @Override public SodiumCapture.Result spectralgi$result() { return spectralgi$copy; }
}

@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager", remap = false)
abstract class SodiumUploadMixin {
    @Inject(method = "uploadResults(Lnet/caffeinemc/mods/sodium/client/gl/device/CommandList;Ljava/util/Collection;)V",
            at = @At("RETURN"))
    private void spectralgi$accept(@Coerce Object commands, Collection<?> accepted, CallbackInfo ci) {
        SodiumCapture.uploaded(accepted);
    }
}

@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager", remap = false)
abstract class SodiumSectionsMixin {
    @Shadow @Final private Long2ReferenceMap<?> sectionByPosition;
    @Shadow private Map<?, ArrayDeque<Object>> taskLists;

    @Inject(method = "updateChunks(Z)V", at = @At("HEAD"))
    private void spectralgi$secondary(boolean immediate, CallbackInfo ci) {
        if (!immediate) SodiumSecondary.schedule(sectionByPosition, taskLists);
    }

    @Inject(method = "onSectionRemoved", at = @At("RETURN"))
    private void spectralgi$remove(int x, int y, int z, CallbackInfo ci) { SodiumCapture.removed(x, y, z); }
}

@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer", remap = false)
abstract class SodiumLayerMixin {
    // The full translucent batch was already submitted under the traced image, including the
    // untraced distance. Never cancel it when the trace is disabled or the current frame failed.
    @Inject(method = "drawChunkLayer", at = @At("HEAD"), cancellable = true)
    private void spectralgi$skipDuplicate(RenderLayer layer, @Coerce Object matrices,
                                          double x, double y, double z, CallbackInfo ci) {
        if (layer == RenderLayer.getTranslucent() && SpectralClient.tracing()) ci.cancel();
    }
}
