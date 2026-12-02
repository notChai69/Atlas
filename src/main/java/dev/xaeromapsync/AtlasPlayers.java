package dev.xaeromapsync;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;

/**
 * Positions of every player for the web map. Xaero's tracker already gives each client all positions,
 * so only one Atlas client (the reporter chosen by the relay) sends them about once a second.
 * Everyone else checks in rarely and takes over when the reporter leaves.
 */
final class AtlasPlayers {
    private static final String SCOPE = "f".repeat(64);
    private static final String INSTALLATION = UUID.randomUUID().toString();
    private static final long MIN_DELAY = 500, MAX_DELAY = 60_000;
    private static long next = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    private static volatile boolean busy;

    record Position(UUID id, String name, double x, double y, double z, String dimension) {}

    private AtlasPlayers() {}

    static void install() {
        ClientTickEvents.END_CLIENT_TICK.register(AtlasPlayers::tick);
    }

    private static void tick(Minecraft client) {
        if (busy || System.nanoTime() - next < 0) return;
        if (client.level == null || client.player == null || client.getConnection() == null
                || !AtlasClient.allowedServer(client) || !AtlasSettings.current().xaero()) {
            next = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            return;
        }
        Map<UUID, Position> players = new LinkedHashMap<>();
        if (AtlasIntegrations.MINIMAP) {
            try {
                XaeroTrackerReader.collect(players);
            } catch (Throwable ignored) {
                // Xaero changed its tracker API; nearby players below still work.
            }
        }
        String here = client.level.dimension().identifier().toString();
        for (AbstractClientPlayer player : client.level.players()) {
            if (player.isRemoved()) continue;
            players.put(player.getUUID(), new Position(player.getUUID(), null, player.getX(), player.getY(), player.getZ(), here));
        }
        var connection = client.getConnection();
        StringBuilder json = new StringBuilder(64 + players.size() * 96).append("{\"p\":[");
        boolean first = true;
        for (Position p : players.values()) {
            var info = connection.getPlayerInfo(p.id());
            String name = p.name() != null ? p.name() : info != null ? info.getProfile().name() : "";
            if (name == null || !name.matches("[A-Za-z0-9_]{1,16}")) name = "";
            if (!first) json.append(',');
            first = false;
            json.append("[\"").append(p.id().toString().replace("-", "")).append("\",\"").append(name).append("\",")
                    .append(num(p.x())).append(',').append(num(p.y())).append(',').append(num(p.z()))
                    .append(",\"").append(p.dimension()).append("\"]");
        }
        json.append("]}");
        busy = true;
        byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        Thread.ofVirtual().name("Atlas players").start(() -> {
            long delay;
            try {
                delay = send(body);
            } catch (Relay.UploadDenied denied) {
                delay = TimeUnit.SECONDS.toMillis(denied.delaySeconds());
            } catch (IOException ex) {
                delay = 15_000;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                delay = 15_000;
            }
            next = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.clamp(delay, MIN_DELAY, MAX_DELAY));
            busy = false;
        });
    }

    private static String num(double value) {
        return Double.isFinite(value) && Math.abs(value) <= 30_000_000 ? String.valueOf(Math.round(value * 100) / 100.0) : "0";
    }

    private static long send(byte[] json) throws IOException, InterruptedException {
        String session = AtlasWriteAuth.session(AtlasTransport.ENDPOINT);
        var gz = new ByteArrayOutputStream();
        try (var out = new GZIPOutputStream(gz)) {
            out.write(json);
        }
        var builder = HttpRequest.newBuilder(URI.create(AtlasTransport.ENDPOINT + Relay.HOST + "/" + SCOPE))
                .timeout(Duration.ofSeconds(8))
                .header("X-Map-Client", INSTALLATION).header("X-Map-Kind", "xaero").header("Cache-Control", "no-store")
                .header("Content-Type", "application/json").header("Content-Encoding", "gzip")
                .header("X-Atlas-Session", session)
                .POST(HttpRequest.BodyPublishers.ofByteArray(gz.toByteArray()));
        var response = AtlasTransport.client().send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 403) AtlasWriteAuth.invalidate(session);
        if (response.statusCode() == 425 || response.statusCode() == 403) return 60_000;
        if (response.statusCode() != 200) return 15_000;
        String text = response.body().trim();
        return text.matches("[0-9]{1,6}") ? Long.parseLong(text) : 10_000;
    }
}
