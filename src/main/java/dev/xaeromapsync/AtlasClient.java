package dev.xaeromapsync;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

public final class AtlasClient implements ClientModInitializer {
    static final Path CONFIG = FabricLoader.getInstance().getConfigDir().resolve("xaeromapsync");
    private static boolean openSettings;

    @Override public void onInitializeClient() {
        AtlasSettings.load();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> {
            dispatcher.register(ClientCommands.literal("atlas").executes(command -> {
                    openSettings = true;
                    return 1;
                }));
            dispatcher.register(ClientCommands.literal("atlas-fill")
                    .executes(command -> {
                        boolean started = requestFill();
                        command.getSource().sendFeedback(Component.translatable(started
                                ? "xaeromapsync.fill.started" : "xaeromapsync.fill.unavailable"));
                        return started ? 1 : 0;
                    })
                    .then(ClientCommands.literal("cancel").executes(command -> {
                        if (cancelFill()) return 1;
                        command.getSource().sendFeedback(Component.translatable("xaeromapsync.fill.not_running"));
                        return 0;
                    })));
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (!openSettings) return;
            openSettings = false;
            client.gui.setScreen(new AtlasSettingsScreen(client.gui.screen()));
        });
        if (AtlasIntegrations.WORLD_MAP) MapSync.install();
        AtlasPlayers.install();
        if (AtlasIntegrations.JOURNEYMAP) JourneySync.install();
        if (AtlasIntegrations.VOXY) {
            if (AtlasIntegrations.WORLD_MAP) VoxySync.install(MapSync::legacyVoxyWorld);
            else VoxySync.install(client -> null);
        }
    }

    static boolean allowedServer(Minecraft client) {
        var server = client.getCurrentServer();
        if (server == null) return false;
        String address = server.ip.trim().toLowerCase(Locale.ROOT);
        return address.equals(Relay.HOST) || address.equals(Relay.HOST + ":25565");
    }

    public static boolean canFillVoxy() {
        return AtlasIntegrations.VOXY && VoxySync.canCatchUp();
    }

    static boolean isFilling() {
        return (AtlasIntegrations.WORLD_MAP && MapSync.isScanning())
                || (AtlasIntegrations.VOXY && VoxySync.isCatchUpPending());
    }

    public static boolean requestFill() {
        if (isFilling()) return true;
        boolean xaero = AtlasIntegrations.WORLD_MAP && MapSync.isActive();
        if (xaero) MapSync.scanMissing();
        boolean voxy = AtlasIntegrations.VOXY && VoxySync.requestCatchUp();
        return xaero || voxy;
    }

    static boolean cancelFill() {
        boolean voxy = AtlasIntegrations.VOXY && VoxySync.cancelCatchUp();
        boolean xaero = AtlasIntegrations.WORLD_MAP && MapSync.cancelScan();
        if (voxy && !xaero) {
            var player = Minecraft.getInstance().player;
            if (player != null) player.sendSystemMessage(Component.translatable("xaeromapsync.fill.cancelled"));
        }
        return xaero || voxy;
    }

    static String hash(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
