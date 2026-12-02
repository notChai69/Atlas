package dev.xaeromapsync;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class Relay {
    static final int LIMIT = 48;
    static final int SELECT_LIMIT = 96;
    static final int SCAN_LIMIT = 192;
    static final int WORLD_CATALOG_PAGE = 128;
    static final int MAX_PAYLOAD_BYTES = 32768;
    private static final int VOXY_COVERAGE_BYTES = 32 * 16384 / 8;
    static final String HOST = "bolt.shoker.su";
    private static final String ENDPOINT = "https://mine.chai69.lol/mapsync/v1/";
    // Both integrations use these lanes. Leave headroom under the 20 GET/s and
    // 35 POST/s edge limits and the 1800 POST/min account limit.
    private static final RequestPacer READS = new RequestPacer(16);
    private static final RequestPacer WRITES = new RequestPacer(24);

    private static final class RequestPacer {
        private final long interval;
        private long next = System.nanoTime();

        RequestPacer(int requestsPerSecond) {
            interval = (TimeUnit.SECONDS.toNanos(1) + requestsPerSecond - 1) / requestsPerSecond;
        }

        void acquire() throws InterruptedException {
            while (true) {
                synchronized (this) {
                    long now = System.nanoTime();
                    long remaining = next - now;
                    if (remaining <= 0) {
                        next = now + interval;
                        return;
                    }
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                }
            }
        }

        synchronized void backOff(long seconds) {
            next = Math.max(next, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
        }
    }

    static <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> body)
            throws IOException, InterruptedException {
        RequestPacer lane = request.method().equals("POST") ? WRITES : READS;
        lane.acquire();
        var response = client.send(request, body);
        if (response.statusCode() == 429) lane.backOff(retryAfter(response));
        return response;
    }

    private static long retryAfter(HttpResponse<?> response) {
        return Math.clamp(response.headers().firstValue("Retry-After")
                .filter(value -> value.matches("[0-9]{1,6}")).map(Long::parseLong).orElse(2L), 1, 60);
    }

    record Chunk(int x, int z) {}
    record Upload(Chunk chunk, byte[] payload, boolean historical, long observed) {
        Upload(Chunk chunk, byte[] payload, boolean historical) { this(chunk, payload, historical, 0); }
    }
    record Update(long revision, Chunk chunk, byte[] payload) {}
    record Batch(String id, List<Upload> outgoing, String author) {
        Batch(String id, List<Upload> outgoing) { this(id, outgoing, null); }
    }
    record ScanStats(long count, long latest) {}
    static final class UploadDenied extends IOException {
        private final int delaySeconds;

        UploadDenied(int status, long retryAfter) {
            super(switch (status) {
                case 425 -> "Atlas write access requested. Waiting for the owner's approval.";
                case 429 -> "Atlas upload rate limit reached. Retrying shortly.";
                default -> "Atlas writing is paused or access was revoked.";
            });
            delaySeconds = switch (status) {
                case 425 -> 20;
                case 429 -> (int) Math.clamp(retryAfter, 1, 60);
                default -> 120;
            };
        }
        UploadDenied(String message) { this(message, null); }
        UploadDenied(String message, Throwable cause) {
            super(message, cause);
            delaySeconds = 120;
        }
        int delaySeconds() { return delaySeconds; }
    }
    record VoxyInventory(Int2LongOpenHashMap entries, long serverTime, long loadedAt, long refreshAge) {
        long previous(Chunk chunk) {
            long entry = entries.getOrDefault(voxyIndex(chunk), -1);
            return entry == -1 ? -1 : entry & 0xffff_ffffL;
        }
        long published(Chunk chunk) { return entries.get(voxyIndex(chunk)) >>> Integer.SIZE; }
        long now() { return serverTime + (System.nanoTime() - loadedAt) / 1_000_000_000L; }
        void acknowledge(Upload item) {
            long old = previous(item.chunk());
            long now = now();
            if (old < 0 || item.observed() > old && now - published(item.chunk()) >= refreshAge) {
                entries.put(voxyIndex(item.chunk()), now << Integer.SIZE | Math.min(now, item.observed()));
            }
        }
    }

    private final String token;
    private final String kind;
    private final String installation = UUID.randomUUID().toString();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    Relay(String token) {
        this(token, "xaero");
    }

    Relay(String token, String kind) {
        this.token = token;
        this.kind = kind;
    }

    List<Update> changes(String scope, long cursor) throws IOException, InterruptedException {
        var updates = read(scope, "?changes=" + cursor, cursor, SCAN_LIMIT);
        if (updates.stream().anyMatch(update -> update.payload().length != 0 && update.payload().length != 32)) {
            throw new IOException("Invalid map change digest");
        }
        return updates;
    }

    ScanStats scanStats(String scope) throws IOException, InterruptedException {
        var uri = URI.create(ENDPOINT + HOST + "/" + scope + "?stats=1");
        var response = send(http, request(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body(); var in = new DataInputStream(body)) {
            if (response.statusCode() != 200) throw new IOException("Map stats returned HTTP " + response.statusCode());
            long count = in.readLong();
            long latest = in.readLong();
            if (count < 0 || latest < count || in.read() != -1) throw new IOException("Invalid map stats");
            return new ScanStats(count, latest);
        }
    }

    String author(String scope, Chunk chunk) throws IOException, InterruptedException {
        var uri = URI.create(ENDPOINT + HOST + "/" + scope + "?author=" + chunk.x() + "," + chunk.z());
        var response = send(http, authenticatedRequest(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() == 204) return null;
            if (response.statusCode() != 200) throw new IOException("Map author returned HTTP " + response.statusCode());
            byte[] data = body.readNBytes(17);
            String name = new String(data, StandardCharsets.US_ASCII);
            if (!name.isEmpty() && !name.matches("[A-Za-z0-9_]{1,16}")) throw new IOException("Invalid map author");
            return name;
        }
    }

    List<Update> scan(String scope, long cursor, long until) throws IOException, InterruptedException {
        return read(scope, "?scan=" + cursor + "&until=" + until, cursor, SCAN_LIMIT);
    }

    List<Update> select(String scope, List<Long> revisions) throws IOException, InterruptedException {
        String selection = String.join(",", revisions.stream().map(String::valueOf).toList());
        return read(scope, "?want=" + selection, 0, SELECT_LIMIT);
    }

    BitSet coverage(String scope, Chunk region) throws IOException, InterruptedException {
        var uri = URI.create(ENDPOINT + HOST + "/" + scope + "?region=" + region.x() + "," + region.z());
        var response = send(http, request(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw new IOException("Map coverage returned HTTP " + response.statusCode());
            byte[] data = body.readNBytes(129);
            if (data.length != 128) throw new IOException("Invalid map coverage");
            return BitSet.valueOf(data);
        }
    }

    static int voxyIndex(Chunk wire) {
        return (wire.z() + 8192) * 32 + wire.x();
    }

    BitSet voxyCoverage(String scope) throws IOException, InterruptedException {
        var uri = URI.create(ENDPOINT + HOST + "/" + scope + "?lod_coverage=1");
        var response = send(http, request(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw new IOException("Voxy coverage returned HTTP " + response.statusCode());
            try (var gzip = new GZIPInputStream(body)) {
                byte[] data = gzip.readNBytes(VOXY_COVERAGE_BYTES + 1);
                if (data.length != VOXY_COVERAGE_BYTES) throw new IOException("Invalid Voxy coverage");
                return BitSet.valueOf(data);
            }
        }
    }

    VoxyInventory voxyInventory(String scope) throws IOException, InterruptedException {
        var uri = URI.create(ENDPOINT + HOST + "/" + scope + "?lod_inventory=2");
        var response = send(http, request(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw new IOException("Voxy inventory returned HTTP " + response.statusCode());
            try (var in = new DataInputStream(new GZIPInputStream(body))) {
                long clock = Integer.toUnsignedLong(in.readInt());
                long age = Integer.toUnsignedLong(in.readInt());
                int count = in.readInt();
                if (age == 0 || count < 0 || count > VOXY_COVERAGE_BYTES * 8) throw new IOException("Invalid Voxy inventory");
                var entries = new Int2LongOpenHashMap(count);
                for (int i = 0; i < count; i++) {
                    int index = in.readInt();
                    long observed = Integer.toUnsignedLong(in.readInt());
                    long published = Integer.toUnsignedLong(in.readInt());
                    if (index < 0 || index >= VOXY_COVERAGE_BYTES * 8 || observed > published || published > clock) {
                        throw new IOException("Invalid Voxy inventory entry");
                    }
                    entries.put(index, published << Integer.SIZE | observed);
                }
                if (in.read() != -1) throw new IOException("Trailing Voxy inventory data");
                return new VoxyInventory(entries, clock, System.nanoTime(), age);
            }
        }
    }

    private List<Update> read(String scope, String query, long cursor, int limit) throws IOException, InterruptedException {
        var request = request(URI.create(ENDPOINT + HOST + "/" + scope + query)).GET().build();
        var response = send(http, request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw new IOException("Map feed returned HTTP " + response.statusCode());
            try (var in = new DataInputStream(new GZIPInputStream(body))) {
                int count = in.readUnsignedShort();
                if (count > limit) throw new IOException("Too many chunks in map feed");
                var updates = new ArrayList<Update>(count);
                for (int i = 0; i < count; i++) {
                    long revision = in.readLong();
                    var chunk = new Chunk(in.readInt(), in.readInt());
                    int length = in.readInt();
                    if (revision <= cursor || length < 0 || length > MAX_PAYLOAD_BYTES
                            || Math.abs((long) chunk.x()) > 1_875_000 || Math.abs((long) chunk.z()) > 1_875_000) {
                        throw new IOException("Invalid map feed record");
                    }
                    var payload = in.readNBytes(length);
                    if (payload.length != length) throw new IOException("Truncated map feed");
                    updates.add(new Update(revision, chunk, payload));
                    cursor = revision;
                }
                if (in.read() != -1) throw new IOException("Trailing map feed data");
                return updates;
            }
        }
    }

    void upload(String scope, Batch batch) throws IOException, InterruptedException {
        upload(scope, batch, null, null);
    }

    void uploadVoxy(String scope, Batch batch, String world, Chunk bucket) throws IOException, InterruptedException {
        upload(scope, batch, world, bucket);
    }

    private void upload(String scope, Batch batch, String world, Chunk bucket) throws IOException, InterruptedException {
        String session = AtlasClient.manualInvite ? null : AtlasWriteAuth.session(http, ENDPOINT, token);
        var body = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(body))) {
            out.writeShort(batch.outgoing().size());
            for (var entry : batch.outgoing()) {
                boolean dated = world != null && entry.observed() != 0;
                out.writeByte(dated ? 2 : entry.historical() ? 0 : 1);
                out.writeInt(entry.chunk().x());
                out.writeInt(entry.chunk().z());
                out.writeInt(entry.payload().length);
                if (dated) out.writeInt((int) entry.observed());
                out.write(entry.payload());
            }
        }
        var request = request(URI.create(ENDPOINT + HOST + "/" + scope))
                .header("Content-Type", "application/octet-stream").header("X-Map-Batch", batch.id());
        if (session != null) request.header("X-Atlas-Session", session);
        if (world != null) {
            request.header("X-Map-World", world).header("X-Map-Bucket", bucket.x() + "," + bucket.z());
        } else if (batch.author() != null && batch.author().matches("[A-Za-z0-9_]{1,16}")) {
            request.header("X-Map-Author", batch.author());
        }
        request.POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
        var response = send(http, request.build(), HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() == 403 && session != null) {
            AtlasWriteAuth.invalidate(session);
            String renewed = AtlasWriteAuth.session(http, ENDPOINT, token);
            response = send(http, request.setHeader("X-Atlas-Session", renewed).build(), HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() == 403) AtlasWriteAuth.invalidate(renewed);
        }
        if (response.statusCode() == 403 || response.statusCode() == 425 || response.statusCode() == 429) {
            throw new UploadDenied(response.statusCode(), retryAfter(response));
        }
        if (response.statusCode() != 204) throw new IOException("Map upload returned HTTP " + response.statusCode());
    }

    List<Chunk> voxyCatalog(String world, Chunk center, int radius) throws IOException, InterruptedException {
        return voxyCatalog(world, "?catalog=" + center.x() + "," + center.z() + "," + radius, 2048);
    }

    List<Chunk> voxyWorldCatalog(String world, Chunk after) throws IOException, InterruptedException {
        return voxyCatalog(world, "?catalog_all=" + (after == null ? "start" : after.x() + "," + after.z()),
                WORLD_CATALOG_PAGE);
    }

    private List<Chunk> voxyCatalog(String world, String query, int limit) throws IOException, InterruptedException {
        var uri = URI.create(ENDPOINT + HOST + "/" + world + query);
        var response = send(http, request(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body(); var in = new DataInputStream(body)) {
            if (response.statusCode() != 200) throw new IOException("Voxy catalog returned HTTP " + response.statusCode());
            int count = in.readUnsignedShort();
            if (count > limit) throw new IOException("Too many Voxy areas");
            var buckets = new ArrayList<Chunk>(count);
            for (int i = 0; i < count; i++) buckets.add(new Chunk(in.readInt(), in.readInt()));
            if (in.read() != -1) throw new IOException("Trailing Voxy areas");
            return buckets;
        }
    }

    private HttpRequest.Builder request(URI uri) throws IOException {
        var settings = AtlasSettings.current();
        if (!(kind.equals("voxy") ? settings.voxy() : settings.xaero())) {
            throw new IOException("Atlas synchronization paused");
        }
        return authenticatedRequest(uri);
    }

    private HttpRequest.Builder authenticatedRequest(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12))
                .header("Authorization", "Bearer " + token)
                .header("X-Map-Client", installation)
                .header("X-Map-Kind", kind)
                .header("Cache-Control", "no-store");
    }
}
