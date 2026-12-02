package dev.xaeromapsync;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import xaero.lib.client.gui.widget.Tooltip;
import xaero.map.gui.GuiTexturedButton;

public final class SyncButton extends GuiTexturedButton {
    private static final Identifier ICON =
            Identifier.fromNamespaceAndPath("xaeromapsync", "textures/gui/fill-missing.png");
    private static final Tooltip IDLE = new Tooltip("xaeromapsync.tooltip");
    private static final Tooltip BOTH = new Tooltip("xaeromapsync.fill.tooltip");
    private static final Tooltip CANCEL = new Tooltip("xaeromapsync.fill.cancel");

    public SyncButton(int x, int y) {
        super(x, y, 20, 20, 0, 0, 16, 16, ICON, unused -> {
            if (AtlasClient.isFilling()) AtlasClient.cancelFill();
            else AtlasClient.requestFill();
        }, () -> AtlasClient.isFilling() ? CANCEL : AtlasClient.canFillVoxy() ? BOTH : IDLE, 16, 32);
    }

    @Override
    public void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        textureY = AtlasClient.isFilling() ? 16 : 0;
        super.extractContents(graphics, mouseX, mouseY, delta);
    }
}
