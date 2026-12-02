package dev.xaeromapsync.mixin;

import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import xaero.lib.client.gui.widget.dropdown.DropDownWidget;

@Mixin(value = DropDownWidget.class, remap = false)
public interface MapDropdownAccessor {
    @Accessor("realOptions") Component[] atlasRealOptions();
    @Accessor("options") Component[] atlasOptions();
    @Invoker("shortenOptions") void atlasShortenOptions();
}
