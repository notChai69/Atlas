package dev.xaeromapsync.mixin;

import dev.xaeromapsync.JourneySync;
import journeymap.client.model.chunk.ChunkMD;
import journeymap.client.model.chunk.ChunkRenderContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Lets JourneyMap see neighbouring Atlas chunks (slopes at chunk edges, biome blending) while Atlas renders. */
@Mixin(value = ChunkRenderContext.class, remap = false)
abstract class JourneyRenderContextMixin {
    @Inject(method = "getChunkMD", at = @At("HEAD"), cancellable = true)
    private void atlas$neighbour(long coord, CallbackInfoReturnable<ChunkMD> cir) {
        ChunkMD chunk = JourneySync.neighbour(coord);
        if (chunk != null) cir.setReturnValue(chunk);
    }
}
