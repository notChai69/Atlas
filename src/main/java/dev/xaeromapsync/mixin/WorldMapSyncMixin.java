package dev.xaeromapsync.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.xaeromapsync.AuthorOption;
import dev.xaeromapsync.AtlasClient;
import dev.xaeromapsync.DiagnosticsButton;
import dev.xaeromapsync.MapDiagnostics;
import dev.xaeromapsync.MapSync;
import dev.xaeromapsync.SyncAnimation;
import dev.xaeromapsync.SyncProgress;
import java.util.ArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xaero.lib.client.gui.widget.Tooltip;
import xaero.map.MapProcessor;
import xaero.map.gui.GuiMap;
import xaero.map.gui.GuiTexturedButton;
import xaero.map.gui.dropdown.rightclick.GuiRightClickMenu;
import xaero.map.gui.dropdown.rightclick.RightClickOption;
import xaero.map.region.texture.RegionTexture;

@Mixin(value = GuiMap.class, remap = false)
abstract class WorldMapSyncMixin {
    @Shadow private Button settingsButton;
    @Shadow private MapProcessor mapProcessor;
    @Shadow private int rightClickX;
    @Shadow private int rightClickZ;
    @Shadow private ResourceKey<Level> rightClickDim;
    @Shadow private GuiRightClickMenu rightClickMenu;
    @Unique private GuiTexturedButton xaeroSync$button;
    @Unique private GuiTexturedButton xaeroSync$diagnosticsButton;
    @Unique private MapDiagnostics.Overlay xaeroSync$diagnostics;
    @Unique private long xaeroSync$recheckDiagnostics;
    @Unique private AuthorOption xaeroSync$author;
    @Unique private SyncAnimation.WorldFrame xaeroSync$worldFrame;
    @Unique private static final Identifier XAERO_SYNC_ICON =
            Identifier.fromNamespaceAndPath("xaeromapsync", "textures/gui/fill-missing.png");

    @Inject(method = "init", at = @At("TAIL"))
    private void addMapSync(CallbackInfo ci) {
        GuiMap screen = (GuiMap) (Object) this;
        xaeroSync$button = null;
        xaeroSync$diagnosticsButton = null;
        xaeroSync$recheckDiagnostics = 0;
        if (settingsButton == null) return;
        int x = settingsButton.getX() + (settingsButton.getWidth() - 20) / 2;
        int y = settingsButton.getY() + settingsButton.getHeight() + 2;
        Tooltip idle = new Tooltip("xaeromapsync.tooltip");
        Tooltip both = new Tooltip("xaeromapsync.fill.tooltip");
        Tooltip scanning = new Tooltip("xaeromapsync.scanning");
        xaeroSync$button = screen.addButton(new GuiTexturedButton(x, y, 20, 20, 0, 0, 16, 16,
                XAERO_SYNC_ICON, unused -> AtlasClient.requestFill(),
                () -> MapSync.isScanning() ? scanning : AtlasClient.canFillVoxy() ? both : idle, 16, 16));
        xaeroSync$diagnosticsButton = screen.addButton(new DiagnosticsButton(x, y + 22));
        updateSyncButton();
    }

    @Inject(method = "extractRenderState", at = @At("HEAD"))
    private void syncButtonState(CallbackInfo ci) {
        updateSyncButton();
        xaeroSync$updateAuthor();
        if (xaeroSync$worldFrame != null) xaeroSync$worldFrame.clear();
        else if (SyncAnimation.hasArrivals()) xaeroSync$worldFrame = new SyncAnimation.WorldFrame();
    }

    @Inject(method = "renderPreDropdown", at = @At("HEAD"))
    private void xaeroSync$drawProgress(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta, CallbackInfo ci) {
        if (xaeroSync$showDiagnostics() && xaeroSync$diagnostics != null) {
            xaeroSync$diagnostics.legend(graphics, Minecraft.getInstance().font, ((GuiMap) (Object) this).height - 56);
        }
        if (xaeroSync$button == null || !xaeroSync$button.visible) return;
        var status = MapSync.scanStatus();
        if (status != null) {
            SyncProgress.render(graphics, xaeroSync$button.getX() + xaeroSync$button.getWidth() + 4,
                    xaeroSync$button.getY() - 3, status);
        }
    }

    @Inject(method = "extractRenderState", at = @At(value = "INVOKE",
            target = "Lxaero/map/gui/GuiMap;renderTexturedModalRectWithLighting3(Lorg/joml/Matrix4f;FFFFLcom/mojang/renderpearl/api/textures/GpuTextureView;ZLxaero/map/graphics/renderer/multitexture/MultiTextureRenderTypeRenderer;)V"))
    private void xaeroSync$recordTile(CallbackInfo ci, @Local(name = "regionTexture") RegionTexture<?> texture,
            @Local(name = "textureX") int x, @Local(name = "textureZ") int z, @Local(name = "textureSize") int size) {
        if (xaeroSync$worldFrame != null && SyncAnimation.hasArrivals()) {
            xaeroSync$worldFrame.record(texture, x, z, size, 0, 0);
        }
    }

    @Inject(method = "extractRenderState", at = @At(value = "INVOKE",
            target = "Lxaero/map/gui/GuiMap;renderTexturedModalSubRectWithLighting(Lorg/joml/Matrix4f;FFFFFFFFLcom/mojang/renderpearl/api/textures/GpuTextureView;ZLxaero/map/graphics/renderer/multitexture/MultiTextureRenderTypeRenderer;)V"))
    private void xaeroSync$recordFallbackTile(CallbackInfo ci, @Local(name = "regionTexture") RegionTexture<?> texture,
            @Local(name = "textureX") int x, @Local(name = "textureZ") int z, @Local(name = "textureSize") int size,
            @Local(name = "insideTextureX") int offsetX, @Local(name = "insideTextureZ") int offsetZ) {
        if (xaeroSync$worldFrame != null && SyncAnimation.hasArrivals()) {
            xaeroSync$worldFrame.record(texture, x, z, size, offsetX, offsetZ);
        }
    }

    @Inject(method = "extractRenderState", at = @At(value = "INVOKE",
            target = "Lxaero/map/graphics/renderer/multitexture/MultiTextureRenderTypeRendererProvider;draw(Lxaero/map/graphics/renderer/multitexture/MultiTextureRenderTypeRenderer;)V",
            ordinal = 1, shift = At.Shift.AFTER))
    private void xaeroSync$drawReveal(CallbackInfo ci, @Local(name = "matrix") Matrix4f matrix,
            @Local(name = "overlayBuffer") VertexConsumer overlay, @Local(name = "renderedCaveLayer") int layer,
            @Local(name = "flooredCameraX") int x, @Local(name = "flooredCameraZ") int z,
            @Local(name = "leftBorder") double left, @Local(name = "topBorder") double top,
            @Local(name = "rightBorder") double right, @Local(name = "bottomBorder") double bottom) {
        if (xaeroSync$worldFrame != null && SyncAnimation.hasArrivals()) {
            SyncAnimation.renderWorld(mapProcessor, layer, matrix, overlay, x, z, left, top, right, bottom, xaeroSync$worldFrame);
        }
        if (xaeroSync$showDiagnostics()) {
            if (xaeroSync$diagnostics == null) xaeroSync$diagnostics = new MapDiagnostics.Overlay();
            xaeroSync$diagnostics.draw(mapProcessor, layer, matrix, overlay, x, z, ((GuiMap) (Object) this).width,
                    left, top, right, bottom);
        }
    }

    @Inject(method = "getRightClickOptions", at = @At("RETURN"))
    private void xaeroSync$addAuthor(CallbackInfoReturnable<ArrayList<RightClickOption>> ci) {
        var result = MapSync.author(mapProcessor, rightClickDim, rightClickX, rightClickZ);
        xaeroSync$author = null;
        if (result == null) return;
        var options = ci.getReturnValue();
        var option = new AuthorOption(options.size(), (GuiMap) (Object) this, result);
        options.add(option);
        if (!option.ready()) xaeroSync$author = option;
    }

    @Inject(method = "removed", at = @At("HEAD"))
    private void xaeroSync$closeDiagnostics(CallbackInfo ci) {
        MapDiagnostics.close();
    }

    @Unique
    private void xaeroSync$updateAuthor() {
        if (xaeroSync$author == null || !xaeroSync$author.ready()) return;
        if (rightClickMenu != null && !rightClickMenu.isClosed() && rightClickMenu.getTarget() == (Object) this) {
            var menu = (MapDropdownAccessor) rightClickMenu;
            int row = xaeroSync$author.row();
            if (row < menu.atlasOptions().length && row < menu.atlasRealOptions().length) {
                var name = xaeroSync$author.getDisplayName();
                menu.atlasOptions()[row] = name;
                menu.atlasRealOptions()[row] = name;
                menu.atlasShortenOptions();
            }
        }
        xaeroSync$author = null;
    }

    @Unique
    private boolean xaeroSync$showDiagnostics() {
        return MapDiagnostics.enabled() && !GuiMap.hiddenUI
                && xaeroSync$diagnosticsButton != null && xaeroSync$diagnosticsButton.visible;
    }

    @Unique
    private void updateSyncButton() {
        if (xaeroSync$button == null) return;
        xaeroSync$button.visible = MapSync.isActive() || AtlasClient.canFillVoxy();
        xaeroSync$button.active = xaeroSync$button.visible && !MapSync.isScanning();
        long now = System.nanoTime();
        if (xaeroSync$diagnosticsButton != null && now >= xaeroSync$recheckDiagnostics) {
            xaeroSync$recheckDiagnostics = now + 250_000_000L;
            xaeroSync$diagnosticsButton.visible = MapSync.diagnosticsAvailable(mapProcessor);
        }
        if (!xaeroSync$showDiagnostics() && xaeroSync$diagnostics != null) {
            xaeroSync$diagnostics = null;
            MapDiagnostics.close();
        }
    }
}
