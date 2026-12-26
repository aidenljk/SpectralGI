package dev.spectralgi.mixin;

import dev.spectralgi.TerrainProvider;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Render-layer ownership is exclusive. Never inject a vanilla per-section redirect into
 * a method which Sodium has replaced, even when using an unrecognised Sodium version. */
public final class TerrainPlugin implements IMixinConfigPlugin {
    @Override public boolean shouldApplyMixin(String target, String mixin) {
        String name = mixin.substring(mixin.lastIndexOf('.') + 1);
        if (name.startsWith("Sodium")) return TerrainProvider.COMPACT;
        return switch (name) {
            case "TerrainStorage", "SectionLookup", "VanillaLayerMixin", "RebuildMixin", "BuiltChunkMixin", "SectionDataMixin" -> TerrainProvider.VANILLA;
            default -> true;
        };
    }
    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String name, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String name, IMixinInfo info) {}
}
