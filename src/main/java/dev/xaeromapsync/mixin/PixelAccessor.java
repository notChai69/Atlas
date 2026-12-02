package dev.xaeromapsync.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import xaero.map.region.MapPixel;

@Mixin(value = MapPixel.class, remap = false)
public interface PixelAccessor {
    @Accessor("light") byte syncLight();
    @Accessor("glowing") boolean syncGlowing();
}
