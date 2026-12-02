package dev.xaeromapsync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
import org.slf4j.LoggerFactory;

public final class AtlasClient implements ClientModInitializer {
    static final Path CONFIG = FabricLoader.getInstance().getConfigDir().resolve("xaeromapsync");
    static boolean manualInvite;
    private static boolean openSettings;

    @Override public void onInitializeClient() {
        AtlasSettings.load();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> {
            dispatcher.register(ClientCommands.literal("atlas").executes(command -> {
                    openSettings = true;
                    return 1;
                }));
            dispatcher.register(ClientCommands.literal("atlas-fill").executes(command -> {
                boolean started = requestFill();
                command.getSource().sendFeedback(Component.translatable(started ? "xaeromapsync.fill.started" : "xaeromapsync.fill.unavailable"));
                return started ? 1 : 0;
            }));
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (!openSettings) return;
            openSettings = false;
            client.gui.setScreen(new AtlasSettingsScreen(client.gui.screen()));
        });
        if (!AtlasIntegrations.WORLD_MAP && !AtlasIntegrations.VOXY) return;
        var log = LoggerFactory.getLogger("Atlas");
        try (var invite = AtlasClient.class.getResourceAsStream("/.invite")) {
            Path override = CONFIG.resolve("invite.txt");
            String token = Files.isRegularFile(override) ? Files.readString(override).trim() : "";
            manualInvite = token.matches("[a-f0-9]{64}");
            if (!manualInvite) token = invite == null ? "" : new String(invite.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!token.matches("[a-f0-9]{64}")) {
                log.warn("Map sharing is disabled until an invite is configured.");
                return;
            }
            if (AtlasIntegrations.WORLD_MAP) MapSync.install(token);
            if (AtlasIntegrations.VOXY) {
                if (AtlasIntegrations.WORLD_MAP) VoxySync.install(token, MapSync::legacyVoxyWorld);
                else VoxySync.install(token, client -> null);
            }
        } catch (IOException ex) {
            log.warn("Could not read the map sharing invite.", ex);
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

    public static boolean requestFill() {
        boolean xaero = AtlasIntegrations.WORLD_MAP && MapSync.isActive();
        if (xaero) MapSync.scanMissing();
        boolean voxy = AtlasIntegrations.VOXY && VoxySync.requestCatchUp();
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
