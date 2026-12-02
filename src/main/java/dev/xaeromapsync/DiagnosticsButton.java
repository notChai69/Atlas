package dev.xaeromapsync;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import xaero.lib.client.gui.widget.Tooltip;
import xaero.map.gui.GuiTexturedButton;

public final class DiagnosticsButton extends GuiTexturedButton {
    private static final Identifier ICON =
            Identifier.fromNamespaceAndPath("xaeromapsync", "textures/gui/diagnostics.png");
    private static final Tooltip SHOW = new Tooltip("xaeromapsync.diagnostics.show");
    private static final Tooltip HIDE = new Tooltip("xaeromapsync.diagnostics.hide");

    public DiagnosticsButton(int x, int y) {
        super(x, y, 20, 20, 0, 0, 16, 16, ICON, unused -> MapDiagnostics.toggle(),
                () -> MapDiagnostics.enabled() ? HIDE : SHOW, 16, 32);
    }

    @Override
    public void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        textureY = MapDiagnostics.enabled() ? 16 : 0;
        super.extractContents(graphics, mouseX, mouseY, delta);
    }
}
