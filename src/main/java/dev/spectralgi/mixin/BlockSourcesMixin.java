package dev.spectralgi.mixin;

import dev.spectralgi.BlockSources;
import java.util.Map;
import net.minecraft.client.texture.atlas.DirectoryAtlasSource;
import net.minecraft.resource.Resource;
import net.minecraft.resource.ResourceFinder;
import net.minecraft.resource.ResourceManager;
import net.minecraft.util.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Drop companion maps before the directory source schedules decoding and mip generation.
 * Single-file, palette and custom atlas sources keep their normal semantics. */
@Mixin(DirectoryAtlasSource.class)
abstract class BlockSourcesMixin {
    @Shadow(remap = false) @Final private String field_41400; // source
    @Shadow(remap = false) @Final private String field_41401; // prefix

    @Redirect(method = "method_47673", at = @At(value = "INVOKE", remap = false,
            target = "Lnet/minecraft/class_7654;method_45113(Lnet/minecraft/class_3300;)Ljava/util/Map;"),
            require = 0, remap = false)
    private Map<Identifier, Resource> spectralgi$baseMaps(ResourceFinder finder, ResourceManager manager) {
        var resources = finder.findResources(manager);
        if (!"block".equals(field_41400) || !"block/".equals(field_41401)) return resources;
        return BlockSources.stitch(manager, resources);
    }
}
