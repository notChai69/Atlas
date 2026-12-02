package dev.xaeromapsync.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.xaeromapsync.VoxySync;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = WorldUpdater.class, remap = false)
abstract class VoxyIngestMixin {
    @WrapMethod(method = "insertUpdate")
    private static void shareNativeIngest(WorldEngine engine, VoxelizedSection section, Operation<Void> original) {
        Object lock = VoxySync.lockFor(engine, section.x, section.z);
        if (lock == null) {
            original.call(engine, section);
            return;
        }
        synchronized (lock) {
            original.call(engine, section);
            VoxySync.observed(engine, section);
        }
    }
}
