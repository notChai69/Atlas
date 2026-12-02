package dev.xaeromapsync.mixin;

import dev.xaeromapsync.MapSync;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import xaero.map.MapWriter;
import xaero.map.region.MapTile;

@Mixin(value = MapWriter.class, remap = false)
abstract class MapWriterMixin {
    @Shadow private int writingLayer;

    @Redirect(method = "writeChunk", at = @At(value = "INVOKE",
            target = "Lxaero/map/region/MapTile;setLoaded(Z)V"))
    private void captureLocalTile(MapTile tile, boolean loaded) {
        tile.setLoaded(loaded);
        if (loaded) MapSync.observed(((MapWriter) (Object) this).getMapProcessor(), writingLayer, tile);
    }
}
