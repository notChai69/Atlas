package dev.xaeromapsync;

import com.mojang.authlib.exceptions.AuthenticationException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;

final class AtlasWriteAuth {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final AtlasWriteAuth INSTANCE = new AtlasWriteAuth();
    private static final String AUTH_SCOPE = "0".repeat(64);
    private UUID account;
    private String session;
    private Relay.UploadDenied failure;
    private long nextAttempt;
    private long refreshAfter;

    static String session(HttpClient http, String endpoint, String reader) throws Relay.UploadDenied, InterruptedException {
        return INSTANCE.obtain(http, endpoint, reader);
    }

    private synchronized String obtain(HttpClient http, String endpoint, String reader)
            throws Relay.UploadDenied, InterruptedException {
        var client = Minecraft.getInstance();
        if (!AtlasClient.allowedServer(client)) throw new Relay.UploadDenied("Atlas is not connected to its shared world.");
        var user = client.getUser();
        UUID profile = user.getProfileId();
        if (!profile.equals(account)) {
            account = profile;
            session = null;
            failure = null;
        }
        long now = System.nanoTime();
        if (session != null && now - refreshAfter < 0) return session;
        if (failure != null && now - nextAttempt < 0) throw failure;

        byte[] proof = new byte[32];
        RANDOM.nextBytes(proof);
        String header = HexFormat.of().formatHex(proof);
        String auth = endpoint + Relay.HOST + "/" + AUTH_SCOPE + "?profile=" + profile.toString().replace("-", "") + "&auth=";
        try {
            String challenge = request(http, auth + "challenge", reader, header, user.getName());
            if (!challenge.matches("[a-f0-9]{40}")) throw new IOException("Invalid Atlas challenge");
            client.services().sessionService().joinServer(profile, user.getAccessToken(), challenge);
            session = request(http, auth + challenge, reader, header, user.getName());
            if (!session.matches("[A-Za-z0-9_-]{75}")) {
                session = null;
                throw new IOException("Invalid Atlas session");
            }
            refreshAfter = System.nanoTime() + TimeUnit.HOURS.toNanos(11);
            failure = null;
            return session;
        } catch (IOException | AuthenticationException ex) {
            failure = ex instanceof Relay.UploadDenied denied ? denied
                    : new Relay.UploadDenied("Atlas could not verify the Minecraft account. Check that the launcher is signed in.", ex);
            nextAttempt = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
            throw failure;
        }
    }

    private static String request(HttpClient http, String uri, String reader, String proof, String player)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + reader)
                .header("X-Atlas-Proof", proof)
                .header("X-Atlas-Player", player)
                .GET().build();
        var response = Relay.send(http, request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() == 403) {
                throw new Relay.UploadDenied("Atlas upload is unavailable for this Minecraft account or uploads are paused.");
            }
            if (response.statusCode() != 200) throw new IOException("Atlas login returned HTTP " + response.statusCode());
            return new String(body.readNBytes(76), StandardCharsets.US_ASCII);
        }
    }

    static void invalidate(String rejected) {
        synchronized (INSTANCE) {
            if (rejected.equals(INSTANCE.session)) INSTANCE.session = null;
        }
    }
}
