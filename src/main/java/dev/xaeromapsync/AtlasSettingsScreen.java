package dev.xaeromapsync;

import java.io.IOException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import org.slf4j.LoggerFactory;

final class AtlasSettingsScreen extends Screen {
    private static final String PREFIX = "xaeromapsync.settings.";
    private static final Component CREDIT = Component.literal("Made by IvanChai");
    private final Screen parent;
    private final AtlasSettings original;
    private boolean xaero, voxy, saveFailed;
    private boolean proxyEnabled, proxyInvalid;
    private String proxyAddress;
    private AtlasSettings.Rate xaeroRate, voxyRate;
    private int top;

    AtlasSettingsScreen(Screen parent) {
        super(Component.translatable(PREFIX + "title"));
        this.parent = parent;
        original = AtlasSettings.current();
        xaero = original.xaero();
        voxy = original.voxy();
        xaeroRate = original.xaeroRate();
        voxyRate = original.voxyRate();
        proxyEnabled = original.proxyEnabled();
        proxyAddress = original.proxyAddress();
    }

    @Override protected void init() {
        top = Math.max(8, height / 2 - 99);
        int column = Math.min(150, (width - 20) / 2);
        int left = width / 2 - column - 3;
        int right = width / 2 + 3;
        var mapRate = addRenderableWidget(rate(xaeroRate).create(right, top + 44, column, 20,
                Component.translatable(PREFIX + "frequency"), (button, value) -> xaeroRate = value));
        var lodRate = addRenderableWidget(rate(voxyRate).create(right, top + 86, column, 20,
                Component.translatable(PREFIX + "frequency"), (button, value) -> voxyRate = value));
        var speedHint = Tooltip.create(Component.translatable(PREFIX + "speed_hint"));
        mapRate.setTooltip(speedHint);
        lodRate.setTooltip(Tooltip.create(Component.translatable(PREFIX + "speed_hint")));
        var map = addRenderableWidget(CycleButton.onOffBuilder(xaero).create(left, top + 44, column, 20,
                Component.literal("Xaero World Map"), (button, value) -> {
                    xaero = value;
                    mapRate.active = value;
                }));
        var lod = addRenderableWidget(CycleButton.onOffBuilder(voxy).create(left, top + 86, column, 20,
                Component.literal("Voxy"), (button, value) -> {
                    voxy = value;
                    lodRate.active = value;
                }));
        map.active = AtlasIntegrations.WORLD_MAP;
        lod.active = AtlasIntegrations.VOXY;
        mapRate.active = map.active && xaero;
        lodRate.active = lod.active && voxy;
        if (!map.active) map.setTooltip(Tooltip.create(Component.translatable(PREFIX + "missing_xaero")));
        if (!lod.active) lod.setTooltip(Tooltip.create(Component.translatable(PREFIX + "missing_voxy")));
        var address = addRenderableWidget(new EditBox(font, right, top + 128, column, 20,
                Component.translatable(PREFIX + "proxy_address")) {
            @Override protected MutableComponent createNarrationMessage() {
                return Component.translatable(PREFIX + "proxy_address");
            }
        });
        address.setMaxLength(512);
        address.addFormatter((text, offset) -> FormattedCharSequence.forward("•".repeat(text.length()), Style.EMPTY));
        address.setValue(proxyAddress);
        address.setResponder(value -> {
            proxyAddress = value;
            address.setSuggestion(value.isEmpty() ? "host:port" : null);
            proxyInvalid = false;
        });
        address.setSuggestion(proxyAddress.isEmpty() ? "host:port" : null);
        address.setTooltip(Tooltip.create(Component.translatable(PREFIX + "proxy_hint")));
        address.setEditable(proxyEnabled);
        addRenderableWidget(CycleButton.onOffBuilder(proxyEnabled).create(left, top + 128, column, 20,
                Component.translatable(PREFIX + "proxy"), (button, value) -> {
                    proxyEnabled = value;
                    proxyInvalid = false;
                    address.setEditable(value);
                }));
        addRenderableWidget(Button.builder(Component.translatable(PREFIX + "save"), unused -> save())
                .bounds(left, top + 158, column, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), unused -> onClose())
                .bounds(right, top + 158, column, 20).build());
    }

    private static CycleButton.Builder<AtlasSettings.Rate> rate(AtlasSettings.Rate selected) {
        return CycleButton.builder(value -> Component.translatable(PREFIX + value.label), selected)
                .withValues(AtlasSettings.Rate.values());
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        graphics.centeredText(font, title, width / 2, top, 0xffffffff);
        graphics.centeredText(font, CREDIT, width / 2, top + 13, 0xffe6ba71);
        graphics.centeredText(font, Component.translatable(PREFIX + "scope", Relay.HOST),
                width / 2, top + 27, 0xffaab9b2);
        String minimap = AtlasIntegrations.MINIMAP ? "minimap_linked" : AtlasIntegrations.WORLD_MAP ? "minimap_absent" : "missing_xaero";
        graphics.centeredText(font, Component.translatable(PREFIX + minimap), width / 2, top + 68, 0xffaab9b2);
        if (!AtlasIntegrations.VOXY) {
            graphics.centeredText(font, Component.translatable(PREFIX + "missing_voxy"), width / 2, top + 110, 0xffaab9b2);
        }
        if (saveFailed || proxyInvalid) {
            graphics.centeredText(font, Component.translatable(PREFIX + (proxyInvalid ? "proxy_invalid" : "error")),
                    width / 2, top + 182, 0xffff8c8c);
        }
    }

    private void save() {
        if (proxyEnabled) {
            try {
                AtlasProxy.parse(proxyAddress);
            } catch (IllegalArgumentException ex) {
                proxyInvalid = true;
                return;
            }
        }
        var settings = new AtlasSettings(xaero, xaeroRate, voxy, voxyRate, proxyEnabled, proxyAddress.trim());
        try {
            if (!settings.equals(original)) settings.save();
            onClose();
        } catch (IOException ex) {
            saveFailed = true;
            LoggerFactory.getLogger("Atlas").warn("Could not save Atlas settings", ex);
        }
    }

    @Override public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
