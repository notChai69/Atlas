package dev.xaeromapsync.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.xaeromapsync.SyncAnimation;
import org.joml.Matrix4f;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xaero.common.graphics.renderer.multitexture.MultiTextureRenderTypeRenderer;
import xaero.common.graphics.renderer.multitexture.MultiTextureRenderTypeRendererProvider;
import xaero.common.minimap.render.MinimapRendererHelper;
import xaero.common.mods.SupportXaeroWorldmap;
import xaero.hud.minimap.module.MinimapSession;
import xaero.map.WorldMapSession;
import xaero.map.region.MapTileChunk;

@Mixin(value = SupportXaeroWorldmap.class, remap = false)
abstract class MinimapSyncMixin {
    @Shadow private int lastRenderedCaveLayer;

    @Inject(method = "prepareMapTexturedRect", at = @At("TAIL"))
    private void xaeroSync$recordTerrain(Matrix4f matrix, float x, float z, int width, int height, float u, float v,
                                         MapTileChunk group, MultiTextureRenderTypeRenderer withLight,
                                         MultiTextureRenderTypeRenderer withoutLight, MinimapRendererHelper helper,
                                         CallbackInfo ci) {
        if (!SyncAnimation.hasArrivals()) return;
        var session = WorldMapSession.getCurrentSession();
        if (session != null) SyncAnimation.terrainDrawn(session.getMapProcessor(), group);
    }

    @Inject(method = "drawMinimap", at = @At(value = "FIELD",
            target = "Lxaero/common/mods/SupportXaeroWorldmap;lastRenderedCaveLayer:I",
            opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER))
    private void drawSync(MinimapSession minimap, PoseStack pose, MinimapRendererHelper helper,
                          int originX, int originZ, int minX, int minZ, int maxX, int maxZ,
                          boolean zooming, double zoom, double scale, VertexConsumer overlay,
                          MultiTextureRenderTypeRendererProvider renderers, CallbackInfo ci) {
        if (!SyncAnimation.hasArrivals()) return;
        var session = WorldMapSession.getCurrentSession();
        if (session != null) {
            var processor = session.getMapProcessor();
            SyncAnimation.render(processor, lastRenderedCaveLayer, pose, overlay,
                    originX, originZ, minX, minZ, maxX, maxZ);
        }
    }
}
