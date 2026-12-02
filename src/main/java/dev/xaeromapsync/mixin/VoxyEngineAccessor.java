package dev.xaeromapsync.mixin;

import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.world.WorldEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = WorldEngine.class, remap = false)
public interface VoxyEngineAccessor {
    @Accessor("storage") SectionStorage sharedMapStorage();
}
