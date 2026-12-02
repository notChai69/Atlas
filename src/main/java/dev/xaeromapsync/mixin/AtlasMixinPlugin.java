package dev.xaeromapsync.mixin;

import dev.xaeromapsync.AtlasIntegrations;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class AtlasMixinPlugin implements IMixinConfigPlugin {
    @Override public boolean shouldApplyMixin(String target, String mixin) {
        if (mixin.endsWith(".MinimapSyncMixin")) return AtlasIntegrations.MINIMAP;
        if (mixin.endsWith(".VoxyEngineAccessor") || mixin.endsWith(".VoxyIngestMixin")) return AtlasIntegrations.VOXY;
        if (mixin.endsWith(".JourneyRenderContextMixin")) return AtlasIntegrations.JOURNEYMAP;
        return AtlasIntegrations.WORLD_MAP;
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public List<String> getMixins() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> other) {}
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
