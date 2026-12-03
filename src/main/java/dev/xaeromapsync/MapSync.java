package dev.xaeromapsync;

import dev.xaeromapsync.Relay.Chunk;
import dev.xaeromapsync.Relay.Update;
import dev.xaeromapsync.Relay.Upload;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xaero.map.MapProcessor;
import xaero.map.WorldMapSession;
import xaero.map.region.MapRegion;
import xaero.map.region.MapTile;
import xaero.map.region.MapTileChunk;
import xaero.map.world.MapDimension;

public final class MapSync {
    private static final Logger LOG = LoggerFactory.getLogger("Atlas");
    private static final Path CHECKPOINTS = AtlasClient.CONFIG;
    private static final Pattern REGION_FILE = Pattern.compile("(-?\\d{1,5})_(-?\\d{1,5})\\.zip");
    private static final int LOADED = 2;
    private static final int QUEUE_LIMIT = 1024;
    private static final long RECENT = TimeUnit.SECONDS.toNanos(60);
    private static final long SCAN_BUDGET = TimeUnit.MICROSECONDS.toNanos(800);
    private static final long REGION_WAIT = TimeUnit.SECONDS.toNanos(8);
    private static final String HISTORY_VERSION = "2";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("Atlas map IO").factory());
    private static final ExecutorService NETWORK = Executors.newFixedThreadPool(3,
            Thread.ofVirtual().name("Atlas request ", 0).factory());
    private static final Map<String, Scope> SCOPES = new HashMap<>();
    private static final LinkedHashMap<AuthorKey, AuthorLookup> AUTHORS = new LinkedHashMap<>(32, 0.75f, true);
    private static final Comparator<Upload> LIVE_FIRST = Comparator.comparing(Upload::historical);
    private static Scope active;
    private static Position activePosition;
    private static net.minecraft.client.multiplayer.ClientLevel activeLevel;
    private static Relay relay;

    record Seen(String hash, long observedAt, long terrainKey) {}
    record Position(String id, MapProcessor processor, MapDimension dimension, String map, int layer, Path folder) {}
    record Startup(long cursor, boolean historyVerified, List<Chunk> history) {}
    record Batch(Relay.Batch sent, List<Update> received, IOException feedFailure) {}
    record Download(List<Import> requested, List<Update> received) {}
    record AuthorKey(String scope, Chunk chunk) {}
    record AuthorLookup(long expires, CompletableFuture<String> result) {}
    public record Author(String name, boolean local) {}

    static final class Import {
        final Update change;
        Update data;
        long inspectUntil;
        long applyUntil;
        long retryAfter;
        boolean refresh;
        boolean confirmedMissing;

        Import(Update change) {
            this.change = change;
        }
    }

    public enum ScanPhase {
        CONNECTING, READING, CHECKING, WAITING, DOWNLOADING, APPLYING, DONE, EMPTY, PARTIAL, FAILED, CANCELLED
    }

    public record ScanStatus(ScanPhase phase, long checked, long total, int added, long seconds, long remaining) {
        public boolean complete() {
            return phase == ScanPhase.DONE || phase == ScanPhase.EMPTY || phase == ScanPhase.PARTIAL
                    || phase == ScanPhase.FAILED || phase == ScanPhase.CANCELLED;
        }
    }

    static final class Manual {
        final ArrayDeque<Update> manifest = new ArrayDeque<>();
        final ArrayDeque<Update> payloads = new ArrayDeque<>();
        final List<Update> missing = new ArrayList<>();
        List<Update> selecting = List.of();
        final Map<Chunk, Boolean> onDisk = new LinkedHashMap<>();
        final Map<Chunk, Long> checkingWait = new HashMap<>();
        final Map<Chunk, Long> applyingWait = new HashMap<>();
        final long startedAt = System.nanoTime();
        Future<Relay.ScanStats> statsRequest;
        Relay.ScanStats stats;
        Future<List<Update>> request;
        CompletableFuture<List<Chunk>> historyRefresh;
        ScanPhase phase = ScanPhase.CONNECTING;
        long cursor;
        long checked;
        boolean downloading;
        boolean lastPage;
        int added;
        int skipped;
    }

    static final class Scope {
        final String id;
        final LinkedHashMap<Chunk, Seen> seen = new LinkedHashMap<>(256, 0.75f, true);
        final Set<Chunk> observed = new java.util.LinkedHashSet<>();
        final Map<Chunk, Upload> outgoing = new LinkedHashMap<>();
        final Map<Chunk, Import> imports = new HashMap<>();
        final ArrayDeque<Import> inspect = new ArrayDeque<>();
        final ArrayDeque<Import> missing = new ArrayDeque<>();
        final ArrayDeque<Import> refresh = new ArrayDeque<>();
        final ArrayDeque<Import> readyMissing = new ArrayDeque<>();
        final ArrayDeque<Import> readyRefresh = new ArrayDeque<>();
        final ArrayDeque<Import> sleeping = new ArrayDeque<>();
        final Map<Chunk, Boolean> archives = new LinkedHashMap<>();
        final Map<MapRegion, Long> saving = new HashMap<>();
        final Map<MapRegion, Long> dirtyRegions = new LinkedHashMap<>();
        final Map<MapRegion, Long> temporarilyLoaded = new HashMap<>();
        final ArrayDeque<Chunk> oldRegions = new ArrayDeque<>();
        final Map<Chunk, Long> delayedHistory = new LinkedHashMap<>();
        final LinkedHashMap<Chunk, Long> diagnosticApplied = new LinkedHashMap<>();
        final CompletableFuture<Startup> startup;
        CompletableFuture<List<Chunk>> historyRefresh;
        CompletableFuture<BitSet> coverageRequest;
        BitSet coverage;
        CompletableFuture<Batch> request;
        CompletableFuture<Download> download;
        List<Import> downloadingImports = List.of();
        Relay.Batch retry;
        volatile long uploadAfter;
        Manual manual;
        ScanStatus scanResult;
        long scanResultUntil;
        long cursor;
        long savedCursor;
        long nextPoll;
        int historyIndex;
        int sleepingUnknownTerrain;
        boolean ready;
        boolean historySaved;
        boolean caughtUp;
        AtlasSettings.Rate rate;
        MapRegion historyLoad;
        long regionWait;

        Scope(Position pos) {
            id = pos.id();
            startup = CompletableFuture.supplyAsync(() -> loadCheckpoint(pos), IO);
        }

        void remember(Chunk chunk, Seen snapshot) {
            seen.put(chunk, snapshot);
            if (seen.size() > 32_768) seen.pollFirstEntry();
        }
    }

    static void install() {
        relay = new Relay("xaero");
        ClientTickEvents.END_CLIENT_TICK.register(MapSync::tick);
    }

    public static void observed(MapProcessor processor, int layer, MapTile tile) {
        Scope scope = active;
        if (scope == null || !AtlasSettings.current().xaero() || scope.observed.size() >= QUEUE_LIMIT
                || !Minecraft.getInstance().isSameThread()) return;
        if (activeLevel == processor.getWorld() && activePosition.processor() == processor && activePosition.layer() == layer
                && activePosition.dimension() == processor.getMapWorld().getCurrentDimension()
                && activePosition.map().equals(activePosition.dimension().getCurrentMultiworld())) {
            scope.observed.add(new Chunk(tile.getChunkX(), tile.getChunkZ()));
        }
    }

    public static boolean isActive() {
        return active != null && AtlasSettings.current().xaero();
    }

    public static boolean diagnosticsAvailable(MapProcessor processor) {
        return relay != null && position(Minecraft.getInstance(), processor) != null;
    }

    public static CompletableFuture<Author> author(MapProcessor processor, ResourceKey<Level> dimension, int x, int z) {
        var client = Minecraft.getInstance();
        Position pos = relay == null ? null : position(client, processor);
        if (pos == null || !pos.dimension().getDimId().equals(dimension)) return null;
        var key = new AuthorKey(pos.id(), new Chunk(x >> 4, z >> 4));
        Scope scope = active;
        Seen seen = scope != null && scope.id.equals(key.scope()) ? scope.seen.get(key.chunk()) : null;
        String local = seen != null && seen.observedAt() != 0 && client.player != null
                ? client.player.getGameProfile().name() : null;
        var result = serverAuthor(key);
        if (local == null) return result.thenApply(name -> new Author(name, false));
        return result.handle((name, failure) -> local.equalsIgnoreCase(name)
                ? new Author(name, false) : new Author(local, true));
    }

    private static CompletableFuture<String> serverAuthor(AuthorKey key) {
        long now = System.nanoTime();
        AuthorLookup cached = AUTHORS.get(key);
        if (cached != null && !cached.result().isCompletedExceptionally() && cached.expires() > now) return cached.result();
        if (AUTHORS.values().stream().filter(entry -> !entry.result().isDone()).limit(2).count() >= 2) {
            return CompletableFuture.failedFuture(new IOException("Atlas has two author requests in flight"));
        }
        CompletableFuture<String> result = scanRequest(() -> relay.author(key.scope(), key.chunk()));
        AUTHORS.put(key, new AuthorLookup(now + TimeUnit.SECONDS.toNanos(8), result));
        if (AUTHORS.size() > 96) AUTHORS.pollFirstEntry();
        return result;
    }

    static int diagnosticArchive(MapProcessor processor, int layer) {
        Scope scope = diagnosticScope(processor, layer);
        return scope == null ? 0 : scope.oldRegions.size() + scope.delayedHistory.size();
    }

    static MapDiagnostics.Marks diagnosticMarks(MapProcessor processor, int layer, MapDiagnostics.Area area, long now) {
        Scope scope = diagnosticScope(processor, layer);
        if (scope == null) return MapDiagnostics.Marks.EMPTY;
        var marks = new MapDiagnostics.Builder(area);
        for (Chunk chunk : scope.observed) marks.add(chunk, MapDiagnostics.State.OUT);
        for (Chunk chunk : scope.outgoing.keySet()) marks.add(chunk, MapDiagnostics.State.OUT);
        for (Chunk chunk : scope.imports.keySet()) marks.add(chunk, MapDiagnostics.State.IN);
        if (scope.request != null && scope.retry != null) {
            for (Upload item : scope.retry.outgoing()) marks.add(item.chunk(), MapDiagnostics.State.WORK);
        }
        for (Import item : scope.downloadingImports) marks.add(item.change.chunk(), MapDiagnostics.State.WORK);
        if (scope.manual != null) {
            Manual scan = scope.manual;
            for (Update item : scan.missing) marks.add(item.chunk(), MapDiagnostics.State.IN);
            for (Update item : scan.selecting) marks.add(item.chunk(), MapDiagnostics.State.WORK);
            for (Update item : scan.payloads) marks.add(item.chunk(), MapDiagnostics.State.WORK);
        }
        scope.diagnosticApplied.entrySet().removeIf(entry -> entry.getValue() <= now);
        for (Chunk chunk : scope.diagnosticApplied.keySet()) marks.add(chunk, MapDiagnostics.State.WORK);
        return marks.finish();
    }

    private static Scope diagnosticScope(MapProcessor processor, int layer) {
        Position pos = activePosition;
        return isActive() && pos != null && pos.processor() == processor && pos.layer() == layer ? active : null;
    }

    static String legacyVoxyWorld(Minecraft client) {
        var session = WorldMapSession.getCurrentSession();
        Position pos = session == null ? null : position(client, session.getMapProcessor());
        return pos == null ? null : pos.dimension().getDimId().identifier() + "\n" + pos.map();
    }

    public static boolean isScanning() {
        return isActive() && active.manual != null;
    }

    public static ScanStatus scanStatus() {
        Scope scope = active;
        if (scope == null) return null;
        long now = System.nanoTime();
        if (scope.manual == null) return now < scope.scanResultUntil ? scope.scanResult : null;
        return snapshotScan(scope.manual, scope.manual.phase, now);
    }

    private static ScanStatus snapshotScan(Manual scan, ScanPhase phase, long now) {
        long elapsed = TimeUnit.NANOSECONDS.toSeconds(now - scan.startedAt);
        long total = scan.stats == null ? -1 : scan.stats.count();
        long remaining = elapsed >= 2 && scan.checked >= 24 && total > scan.checked
                ? Math.max(1, Math.round((total - scan.checked) * ((double) elapsed / scan.checked))) : -1;
        return new ScanStatus(phase, scan.checked, total, scan.added, elapsed, remaining);
    }

    public static void scanMissing() {
        Scope scope = active;
        if (!isActive() || scope.manual != null) return;
        scope.manual = new Manual();
        if (scope.ready && scope.oldRegions.isEmpty() && scope.delayedHistory.isEmpty() && scope.historyRefresh == null) {
            Path folder = activePosition.folder();
            scope.historyRefresh = CompletableFuture.supplyAsync(() -> findSavedRegions(folder), IO);
            scope.manual.historyRefresh = scope.historyRefresh;
        }
    }

    static boolean cancelScan() {
        Scope scope = active;
        if (!isScanning()) return false;
        Manual scan = scope.manual;
        cancelRequests(scope, scan);
        finishScan(scope, scan, ScanPhase.CANCELLED, System.nanoTime());
        return true;
    }

    private static void cancelRequests(Scope scope, Manual scan) {
        if (scan.statsRequest != null) scan.statsRequest.cancel(true);
        if (scan.request != null) scan.request.cancel(true);
        if (scan.historyRefresh != null && scope.historyRefresh == scan.historyRefresh) {
            scan.historyRefresh.cancel(false);
            scope.historyRefresh = null;
        }
    }

    private static void tick(Minecraft client) {
        var settings = AtlasSettings.current();
        if (!settings.xaero() && active != null) {
            flushRegions(active, activePosition.processor(), Long.MAX_VALUE);
            if (active.manual != null) cancelRequests(active, active.manual);
            active.manual = null;
            active.scanResult = null;
            active.scanResultUntil = 0;
            SyncAnimation.clear();
        }
        WorldMapSession session = settings.xaero() ? WorldMapSession.getCurrentSession() : null;
        Position pos = session == null ? null : position(client, session.getMapProcessor());
        if (pos == null) {
            active = null;
            activePosition = null;
            activeLevel = null;
            return;
        }
        Scope scope = SCOPES.computeIfAbsent(pos.id(), unused -> new Scope(pos));
        if (active != scope) LOG.info("Map sharing active for {} ({})", Relay.HOST, pos.folder().getFileName());
        active = scope;
        activePosition = pos;
        activeLevel = client.level;
        if (scope.rate != settings.xaeroRate()) {
            scope.rate = settings.xaeroRate();
            scope.nextPoll = 0;
        }
        if (!scope.ready) {
            if (!scope.startup.isDone()) return;
            Startup startup = scope.startup.join();
            scope.cursor = startup.cursor();
            scope.savedCursor = startup.cursor();
            scope.oldRegions.addAll(startup.history());
            scope.historySaved = startup.historyVerified();
            scope.ready = true;
        }
        long now = System.nanoTime();
        capture(scope, pos, now);
        receive(scope, now);
        importUpdates(scope, pos, now);
        runScan(scope, pos, now);
        seedHistory(scope, pos, now);
        flushRegions(scope, pos.processor(), now);
        releaseReadOnlyRegions(scope, client);
        saveCheckpoint(scope, now);
        if (scope.request == null && now >= scope.nextPoll && scope.inspect.size() < QUEUE_LIMIT) poll(scope, now);
    }

    private static void runScan(Scope scope, Position pos, long now) {
        Manual scan = scope.manual;
        if (scan == null) return;
        if (scan.stats == null) {
            if (scan.statsRequest == null) {
                scan.statsRequest = NETWORK.submit(() -> relay.scanStats(scope.id));
                return;
            }
            if (!scan.statsRequest.isDone()) return;
            if (scan.statsRequest.state() != Future.State.SUCCESS) {
                finishScan(scope, scan, ScanPhase.FAILED, now);
                return;
            }
            scan.stats = scan.statsRequest.resultNow();
            scan.statsRequest = null;
            if (scan.stats.count() == 0) {
                finishScan(scope, scan, ScanPhase.EMPTY, now);
                return;
            }
        }
        if (scan.request != null && scan.request.isDone()) {
            if (scan.request.state() != Future.State.SUCCESS) {
                finishScan(scope, scan, ScanPhase.FAILED, now);
                return;
            }
            var result = scan.request.resultNow();
            if (scan.downloading) {
                scan.payloads.addAll(result);
                scan.selecting = List.of();
            } else {
                scan.manifest.addAll(result);
                scan.lastPage = result.size() < Relay.SCAN_LIMIT;
                if (!result.isEmpty()) scan.cursor = result.getLast().revision();
            }
            scan.request = null;
        }

        boolean waitingOnRegion = false;
        scan.phase = ScanPhase.CHECKING;
        int checks = Math.min(64, scan.manifest.size());
        long deadline = System.nanoTime() + SCAN_BUDGET;
        for (int i = 0; i < checks && (i == 0 || System.nanoTime() < deadline); i++) {
            Update item = scan.manifest.removeFirst();
            Chunk chunk = item.chunk();
            Chunk location = new Chunk(chunk.x() >> 5, chunk.z() >> 5);
            MapRegion current = pos.processor().getLeafMapRegion(pos.layer(), location.x(), location.z(), false);
            Boolean explored = explored(current, chunk);
            if (explored != null) {
                if (!explored) scan.missing.add(item);
                scan.checked++;
                scan.checkingWait.remove(location);
                continue;
            }
            boolean present = scan.onDisk.computeIfAbsent(location, key ->
                    Files.isRegularFile(pos.folder().resolve(key.x() + "_" + key.z() + ".zip")));
            if (scan.onDisk.size() > QUEUE_LIMIT) scan.onDisk.clear();
            if (!present) {
                scan.missing.add(item);
            } else if (loadedRegion(scope, pos, location, chunk) == null) {
                if (now - scan.checkingWait.computeIfAbsent(location, unused -> now) < REGION_WAIT) {
                    scan.manifest.addLast(item);
                    waitingOnRegion = true;
                    continue;
                }
                scan.skipped++;
            } else {
                scan.manifest.addLast(item);
                continue;
            }
            scan.checked++;
        }

        int attempts = Math.min(24, scan.payloads.size());
        if (attempts != 0) scan.phase = ScanPhase.APPLYING;
        deadline = System.nanoTime() + scope.rate.applyBudget;
        for (int i = 0; i < attempts && (i == 0 || System.nanoTime() < deadline); i++) {
            Update update = scan.payloads.removeFirst();
            Chunk chunk = update.chunk();
            Chunk location = new Chunk(chunk.x() >> 5, chunk.z() >> 5);
            MapRegion region = loadedRegion(scope, pos, location, chunk);
            if (region == null || !apply(scope, pos, region, update, hash(update.payload()), now, true)) {
                if (now - scan.applyingWait.computeIfAbsent(location, unused -> now) < REGION_WAIT) {
                    scan.payloads.addLast(update);
                    waitingOnRegion = true;
                    continue;
                }
                scan.skipped++;
            } else {
                scan.applyingWait.remove(location);
            }
        }

        if (scan.request != null) {
            if (attempts == 0 && checks == 0) scan.phase = scan.downloading ? ScanPhase.DOWNLOADING : ScanPhase.READING;
            return;
        }
        int batchLimit = downloadLimit(scope);
        if (!scan.missing.isEmpty() && scan.payloads.size() < batchLimit
                && (scan.manifest.isEmpty() || scan.missing.size() >= batchLimit || !scan.checkingWait.isEmpty())) {
            var batch = scan.missing.subList(0, Math.min(batchLimit, scan.missing.size()));
            scan.selecting = List.copyOf(batch);
            var selection = batch.stream().map(Update::revision).toList();
            batch.clear();
            scan.downloading = true;
            scan.phase = ScanPhase.DOWNLOADING;
            scan.request = NETWORK.submit(() -> relay.select(scope.id, selection));
        } else if (!scan.manifest.isEmpty() || !scan.payloads.isEmpty() || !scan.missing.isEmpty()) {
            if (waitingOnRegion) scan.phase = ScanPhase.WAITING;
        } else if (scan.lastPage) {
            finishScan(scope, scan, scan.skipped == 0 ? ScanPhase.DONE : ScanPhase.PARTIAL, now);
        } else {
            long cursor = scan.cursor;
            long until = scan.stats.latest();
            scan.downloading = false;
            scan.phase = ScanPhase.READING;
            scan.request = NETWORK.submit(() -> relay.scan(scope.id, cursor, until));
        }
    }

    private static <T> CompletableFuture<T> scanRequest(java.util.concurrent.Callable<T> request) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return request.call();
            } catch (Exception ex) {
                throw new CompletionException(ex);
            }
        }, NETWORK);
    }

    private static void finishScan(Scope scope, Manual scan, ScanPhase phase, long now) {
        scope.scanResult = snapshotScan(scan, phase, now);
        scope.scanResultUntil = now + TimeUnit.SECONDS.toNanos(7);
        scope.manual = null;
        String key = switch (phase) {
            case FAILED -> "xaeromapsync.failed";
            case PARTIAL -> "xaeromapsync.partial";
            case CANCELLED -> "xaeromapsync.cancelled";
            default -> "xaeromapsync.done";
        };
        var player = Minecraft.getInstance().player;
        if (player != null) player.sendSystemMessage(Component.translatable(key, scan.added));
    }

    private static Position position(Minecraft client, MapProcessor processor) {
        if (!AtlasClient.allowedServer(client) || client.level == null || processor.getWorld() != client.level
                || !processor.isMapWorldUsable() || !processor.isCurrentMultiworldWritable()
                || processor.isCurrentMapLocked()) return null;
        var dimension = processor.getMapWorld().getCurrentDimension();
        if (dimension == null || !dimension.getDimId().equals(client.level.dimension())) return null;
        String map = dimension.getCurrentMultiworld();
        if (map == null) return null;
        if (!map.equals("mw$default")) {
            var playerMap = dimension.getPlayerMapKey();
            if (playerMap == null || !map.equals(playerMap.getMw())) return null;
        }
        int layer = processor.getCurrentCaveLayer();
        String identity = dimension.getDimId().identifier() + "\n" + map + "\n" + layer;
        Path base = dimension.getMainFolderPath().resolve(map);
        return new Position(hash(identity.getBytes(StandardCharsets.UTF_8)), processor, dimension, map, layer,
                processor.getMapSaveLoad().getCaveLayerFolder(layer, base));
    }

    private static void capture(Scope scope, Position pos, long now) {
        Iterator<Chunk> iterator = scope.observed.iterator();
        for (int i = 0; i < 12 && iterator.hasNext(); i++) {
            Chunk chunk = iterator.next();
            if (scope.outgoing.size() >= QUEUE_LIMIT && !scope.outgoing.containsKey(chunk)) break;
            iterator.remove();
            MapRegion region = pos.processor().getLeafMapRegion(pos.layer(), chunk.x() >> 5, chunk.z() >> 5, false);
            if (region != null) snapshot(scope, region, chunk, false, now);
        }
    }

    private static void snapshot(Scope scope, MapRegion region, Chunk chunk, boolean history, long now) {
        byte[] payload;
        long terrainKey;
        Seen old = scope.seen.get(chunk);
        boolean alreadyObserved = old != null && old.observedAt() != 0;
        synchronized (region) {
            try {
                MapTile tile = tileAt(region, chunk);
                if (tile == null || !tile.isLoaded()) return;
                terrainKey = TileCodec.terrainKey(tile);
                if (!history && alreadyObserved && old.terrainKey() == terrainKey) return;
                payload = TileCodec.encode(tile);
            } catch (IOException | RuntimeException ex) {
                LOG.debug("Could not encode map chunk {}", chunk, ex);
                return;
            }
        }
        if (payload == null) return;
        String hash = hash(payload);
        if (!history && alreadyObserved && old.hash().equals(hash)) return;
        if (!history || old == null) scope.remember(chunk, new Seen(hash, history ? 0 : now, terrainKey));
        scope.outgoing.put(chunk, new Upload(chunk, payload, history));
    }

    private static void poll(Scope scope, long now) {
        if (scope.retry == null && !scope.outgoing.isEmpty()) {
            int limit = scope.rate == AtlasSettings.Rate.LIGHT ? Relay.LIMIT / 2 : Relay.LIMIT;
            var outgoing = scope.outgoing.values().stream().sorted(LIVE_FIRST).limit(limit).toList();
            var player = Minecraft.getInstance().player;
            scope.retry = new Relay.Batch(UUID.randomUUID().toString(), outgoing,
                    player == null ? null : player.getGameProfile().name());
        }
        Relay.Batch outgoing = now >= scope.uploadAfter ? scope.retry : null;
        long cursor = scope.cursor;
        long interval = outgoing == null ? 1700 : scope.outgoing.size() > Relay.LIMIT ? 500 : 850;
        scope.nextPoll = now + scope.rate.delay(interval);
        scope.request = CompletableFuture.supplyAsync(() -> {
            Relay.Batch uploaded = null;
            try {
                if (outgoing != null) {
                    try {
                        relay.upload(scope.id, outgoing);
                        uploaded = outgoing;
                    } catch (Relay.UploadDenied ex) {
                        if (scope.uploadAfter == 0) LOG.warn(ex.getMessage());
                        scope.uploadAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(ex.delaySeconds());
                    }
                }
                try {
                    return new Batch(uploaded, relay.changes(scope.id, cursor), null);
                } catch (IOException ex) {
                    return new Batch(uploaded, List.of(), ex);
                }
            } catch (IOException | InterruptedException ex) {
                throw new CompletionException(ex);
            }
        }, NETWORK);
    }

    private static void receive(Scope scope, long now) {
        if (scope.request == null || !scope.request.isDone()) return;
        try {
            Batch batch = scope.request.join();
            if (batch.sent() != null) {
                scope.uploadAfter = 0;
                for (Upload sent : batch.sent().outgoing()) {
                    scope.outgoing.remove(sent.chunk(), sent);
                    AUTHORS.remove(new AuthorKey(scope.id, sent.chunk()));
                }
                scope.retry = null;
            }
            if (batch.feedFailure() != null) {
                onRelayFailure(scope, now, batch.feedFailure());
            } else {
                scope.caughtUp = batch.received().size() < Relay.SCAN_LIMIT;
                for (Update change : batch.received()) {
                    AUTHORS.remove(new AuthorKey(scope.id, change.chunk()));
                    if (change.payload().length == 0) {
                        scope.imports.remove(change.chunk());
                    } else {
                        var candidate = new Import(change);
                        scope.imports.put(change.chunk(), candidate);
                        scope.inspect.addLast(candidate);
                    }
                    scope.cursor = change.revision();
                }
                if (!scope.caughtUp) scope.nextPoll = Math.min(scope.nextPoll, now + scope.rate.delay(350));
            }
        } catch (CompletionException ex) {
            onRelayFailure(scope, now, ex.getCause());
        } finally {
            scope.request = null;
        }
    }

    private static void onRelayFailure(Scope scope, long now, Throwable cause) {
        LOG.debug("Map relay unavailable", cause);
        scope.nextPoll = now + TimeUnit.SECONDS.toNanos(15);
    }

    private static void importUpdates(Scope scope, Position pos, long now) {
        receiveDownload(scope, now);
        while (!scope.sleeping.isEmpty() && scope.sleeping.getFirst().retryAfter <= now) {
            Import item = scope.sleeping.removeFirst();
            if (item.confirmedMissing) scope.sleepingUnknownTerrain--;
            if (scope.imports.get(item.change.chunk()) == item) {
                (item.refresh ? scope.refresh : scope.missing).addLast(item);
            }
        }
        classifyImports(scope, pos, now);
        applyImports(scope, pos, scope.readyMissing, now);
        boolean firstFill = scope.inspect.isEmpty() && scope.missing.isEmpty() && scope.readyMissing.isEmpty()
                && scope.sleepingUnknownTerrain == 0;
        boolean canRefresh = firstFill && scope.manual == null && scope.caughtUp;
        if (canRefresh) applyImports(scope, pos, scope.readyRefresh, now);
        if (scope.download == null) {
            if (!scope.missing.isEmpty() && scope.readyMissing.size() < Relay.SELECT_LIMIT * 2) {
                downloadImports(scope, scope.missing, now);
            } else if (canRefresh && scope.readyRefresh.size() < Relay.SELECT_LIMIT * 2) {
                downloadImports(scope, scope.refresh, now);
            }
        }
    }

    private static void classifyImports(Scope scope, Position pos, long now) {
        int checks = Math.min(32, scope.inspect.size());
        var requested = new java.util.HashSet<Chunk>();
        int compareBudget = 8;
        long deadline = System.nanoTime() + SCAN_BUDGET;
        for (int i = 0; i < checks && (i == 0 || System.nanoTime() < deadline); i++) {
            Import item = scope.inspect.removeFirst();
            Chunk chunk = item.change.chunk();
            if (scope.imports.get(chunk) != item) continue;
            Seen previous = scope.seen.get(chunk);
            if (previous != null && previous.hash().equals(HexFormat.of().formatHex(item.change.payload()))) {
                scope.imports.remove(chunk);
                continue;
            }
            Chunk location = new Chunk(chunk.x() >> 5, chunk.z() >> 5);
            MapRegion current = pos.processor().getLeafMapRegion(pos.layer(), location.x(), location.z(), false);
            Boolean explored = explored(current, chunk);
            if (explored == null && !hasArchive(scope, pos, location)) explored = false;
            if (explored == null) {
                if (item.inspectUntil == 0) item.inspectUntil = now + TimeUnit.SECONDS.toNanos(5);
                if (now < item.inspectUntil) {
                    if (requested.size() < 3 && requested.add(location)) loadedRegion(scope, pos, location, chunk);
                    scope.inspect.addLast(item);
                    continue;
                }
            }
            item.refresh = Boolean.TRUE.equals(explored);
            item.confirmedMissing = Boolean.FALSE.equals(explored);
            if (item.refresh && current != null && compareBudget > 0) {
                compareBudget--;
                if (matches(current, chunk, item.change.payload())) {
                    scope.imports.remove(chunk);
                    continue;
                }
            }
            (item.refresh ? scope.refresh : scope.missing).addLast(item);
        }
    }

    private static boolean matches(MapRegion region, Chunk chunk, byte[] digest) {
        synchronized (region) {
            MapTile tile = tileAt(region, chunk);
            if (tile == null || !tile.isLoaded()) return false;
            try {
                byte[] local = TileCodec.encode(tile);
                return local != null && HexFormat.of().formatHex(digest).equals(hash(local));
            } catch (IOException ex) {
                return false;
            }
        }
    }

    private static Boolean explored(MapRegion region, Chunk chunk) {
        if (region == null) return null;
        synchronized (region) {
            if (region.getLoadState() != LOADED || !region.isResting()) return null;
            var group = region.getChunk((chunk.x() >> 2) & 7, (chunk.z() >> 2) & 7);
            if (group != null && group.getLoadState() != LOADED) return null;
            MapTile tile = tileAt(region, chunk);
            return tile != null && tile.isLoaded();
        }
    }

    private static boolean hasArchive(Scope scope, Position pos, Chunk location) {
        Boolean known = scope.archives.get(location);
        if (known == null) {
            known = Files.isRegularFile(pos.folder().resolve(location.x() + "_" + location.z() + ".zip"));
            if (scope.archives.size() >= QUEUE_LIMIT) scope.archives.clear();
            scope.archives.put(location, known);
        }
        return known;
    }

    private static void downloadImports(Scope scope, ArrayDeque<Import> queue, long now) {
        int limit = downloadLimit(scope);
        var batch = new ArrayList<Import>(limit);
        int available = Math.min(queue.size(), Relay.SCAN_LIMIT);
        for (int i = 0; i < available && batch.size() < limit; i++) {
            Import item = queue.removeFirst();
            if (scope.imports.get(item.change.chunk()) != item) continue;
            if (item.retryAfter > now || item.refresh && protectedLocally(scope, item.change.chunk(), now)) {
                queue.addLast(item);
            } else {
                batch.add(item);
            }
        }
        if (batch.isEmpty()) return;
        var revisions = batch.stream().map(item -> item.change.revision()).toList();
        scope.download = scanRequest(() -> new Download(batch, relay.select(scope.id, revisions)));
        scope.downloadingImports = batch;
    }

    private static int downloadLimit(Scope scope) {
        return scope.rate == AtlasSettings.Rate.LIGHT ? Relay.SELECT_LIMIT / 2 : Relay.SELECT_LIMIT;
    }

    private static void receiveDownload(Scope scope, long now) {
        if (scope.download == null || !scope.download.isDone()) return;
        try {
            Download download = scope.download.join();
            var received = new HashMap<Long, Update>();
            for (Update item : download.received()) received.put(item.revision(), item);
            for (Import item : download.requested()) {
                Chunk chunk = item.change.chunk();
                if (scope.imports.get(chunk) != item) continue;
                item.data = received.get(item.change.revision());
                if (item.data == null) {
                    // This revision was superseded while fetching. The feed carries its replacement.
                    scope.imports.remove(chunk);
                } else {
                    (item.refresh ? scope.readyRefresh : scope.readyMissing).addLast(item);
                }
            }
        } catch (CompletionException ex) {
            LOG.debug("Could not fetch chunks from the map relay", ex.getCause());
            for (Import item : scope.downloadingImports) {
                item.retryAfter = now + TimeUnit.SECONDS.toNanos(5);
                (item.refresh ? scope.refresh : scope.missing).addLast(item);
            }
        } finally {
            scope.download = null;
            scope.downloadingImports = List.of();
        }
    }

    private static void applyImports(Scope scope, Position pos, ArrayDeque<Import> ready, long now) {
        int available = Math.min(24, ready.size());
        long deadline = System.nanoTime() + scope.rate.applyBudget;
        for (int i = 0; i < available && (i == 0 || System.nanoTime() < deadline); i++) {
            Import item = ready.removeFirst();
            Chunk chunk = item.change.chunk();
            if (scope.imports.get(chunk) != item) continue;
            if (item.retryAfter > now || item.refresh && protectedLocally(scope, chunk, now)) {
                ready.addLast(item);
                continue;
            }
            Chunk location = new Chunk(chunk.x() >> 5, chunk.z() >> 5);
            MapRegion region = loadedRegion(scope, pos, location, chunk);
            if (!item.refresh && Boolean.TRUE.equals(explored(region, chunk))) {
                item.refresh = true;
                item.confirmedMissing = false;
                scope.readyRefresh.addLast(item);
            } else if (protectedLocally(scope, chunk, now)) {
                ready.addLast(item);
            } else if (region != null && apply(scope, pos, region, item.data, hash(item.data.payload()), now, false)) {
                scope.imports.remove(chunk);
                scope.archives.put(location, true);
            } else if (item.applyUntil != 0 && now >= item.applyUntil) {
                item.data = null;
                item.applyUntil = 0;
                item.retryAfter = now + TimeUnit.SECONDS.toNanos(6);
                scope.sleeping.addLast(item);
                if (item.confirmedMissing) scope.sleepingUnknownTerrain++;
            } else {
                if (item.applyUntil == 0) item.applyUntil = now + TimeUnit.SECONDS.toNanos(3);
                item.retryAfter = now + TimeUnit.MILLISECONDS.toNanos(150);
                ready.addLast(item);
            }
        }
    }

    private static boolean protectedLocally(Scope scope, Chunk chunk, long now) {
        Upload outgoing = scope.outgoing.get(chunk);
        Seen local = scope.seen.get(chunk);
        return scope.observed.contains(chunk) || outgoing != null && !outgoing.historical()
                || local != null && local.observedAt() != 0 && now - local.observedAt() < RECENT;
    }

    private static boolean apply(Scope scope, Position pos, MapRegion region, Update update, String digest,
                                 long now, boolean missingOnly) {
        MapProcessor processor = pos.processor();
        Chunk chunk = update.chunk();
        synchronized (region.writerThreadPauseSync) {
            synchronized (region) {
                if (region.isWritingPaused() || region.getLoadState() != LOADED || !region.isResting()) return false;
                int groupX = (chunk.x() >> 2) & 7;
                int groupZ = (chunk.z() >> 2) & 7;
                MapTileChunk group = region.getChunk(groupX, groupZ);
                if (group != null && (group.getLoadState() != LOADED || group.getLeafTexture().shouldDownloadFromPBO())) {
                    return false;
                }
                MapTile tile = tileAt(region, chunk);
                if (missingOnly && tile != null && tile.isLoaded()) return true;
                try {
                    boolean unexplored = tile == null || !tile.isLoaded();
                    Seen previous = scope.seen.get(chunk);
                    byte[] current = unexplored ? null : TileCodec.encode(tile);
                    long currentKey = unexplored ? 0L : TileCodec.terrainKey(tile);
                    if (current != null && digest.equals(hash(current))) {
                        scope.remember(chunk, new Seen(digest, 0, currentKey));
                        return true;
                    }
                    var terrain = TileCodec.decode(update.payload(), processor);
                    long incomingKey = terrain.terrainKey();
                    if (!unexplored && currentKey == incomingKey) {
                        scope.remember(chunk, new Seen(digest, 0, currentKey));
                        return true;
                    }
                    boolean created = group == null;
                    if (created) {
                        group = new MapTileChunk(region, chunk.x() >> 2, chunk.z() >> 2);
                        group.setLoadState((byte) LOADED);
                        region.setChunk(groupX, groupZ, group);
                    }
                    var texture = group.getLeafTexture();
                    int oldTextureVersion = texture.getTextureVersion();
                    if (tile == null) tile = processor.getTilePool().get(processor.getCurrentDimension(), chunk.x(), chunk.z());
                    terrain.writeTo(tile);
                    group.setTile(chunk.x() & 3, chunk.z() & 3, tile, processor.getBlockStateShortShapeCache(), processor);
                    tile.setWrittenOnce(true);
                    tile.setLoaded(true);
                    group.setChanged(true);
                    markForRebuild(region, group, groupX, groupZ);
                    if (group.includeInSave()) group.setHasHadTerrain();
                    if (created) processor.getMapRegionHighlightsPreparer().prepare(region, groupX, groupZ, false);
                    region.setBeingWritten(true);
                    region.setHasHadTerrain();
                    region.setAllCachePrepared(false);
                    scope.temporarilyLoaded.remove(region);
                    scope.saving.put(region, now);
                    if (scope.dirtyRegions.putIfAbsent(region, now + TimeUnit.MILLISECONDS.toNanos(100)) == null) {
                        region.setResaving(true);
                    }
                    scope.remember(chunk, new Seen(digest, 0, incomingKey));
                    if (unexplored && previous == null) {
                        SyncAnimation.add(chunk, processor, pos.layer(), texture, oldTextureVersion, true, now);
                    }
                    if (MapDiagnostics.view() != null) {
                        scope.diagnosticApplied.put(chunk, now + TimeUnit.MILLISECONDS.toNanos(500));
                        if (scope.diagnosticApplied.size() > QUEUE_LIMIT) scope.diagnosticApplied.pollFirstEntry();
                    }
                    if (missingOnly) {
                        scope.manual.added++;
                        Import pending = scope.imports.get(chunk);
                        if (pending != null && pending.change.revision() <= update.revision()) scope.imports.remove(chunk);
                    }
                } catch (IOException ex) {
                    LOG.debug("Skipped incompatible map chunk {}", chunk, ex);
                    return true;
                }
            }
        }
        return true;
    }

    /**
     * Xaero rebuilds a tile group's texture from "changed" only in its writer, which runs around the player.
     * Imported chunks are usually far away, so ask the texture pass to rebuild them (and the neighbours whose
     * edge shading depends on them); this bumps the leaf texture version, which also refreshes the zoomed-out view.
     */
    private static void markForRebuild(MapRegion region, MapTileChunk group, int groupX, int groupZ) {
        group.setToUpdateBuffers(true);
        for (int dx = 0; dx <= 1; dx++) {
            for (int dz = 0; dz <= 1; dz++) {
                if (dx == 0 && dz == 0 || groupX + dx > 7 || groupZ + dz > 7) continue;
                MapTileChunk neighbour = region.getChunk(groupX + dx, groupZ + dz);
                if (neighbour != null && neighbour.getLoadState() == LOADED) neighbour.setToUpdateBuffers(true);
            }
        }
    }

    private static void flushRegions(Scope scope, MapProcessor processor, long now) {
        var entries = scope.dirtyRegions.entrySet().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            if (entry.getValue() > now) continue;
            MapRegion region = entry.getKey();
            synchronized (region) {
                region.setResaving(true);
            }
            region.requestRefresh(processor);
            entries.remove();
        }
    }

    private static void seedHistory(Scope scope, Position pos, long now) {
        if (scope.historyRefresh != null && scope.historyRefresh.isDone()) {
            scope.oldRegions.addAll(scope.historyRefresh.join());
            scope.historyRefresh = null;
        }
        var delayed = scope.delayedHistory.entrySet().iterator();
        while (delayed.hasNext()) {
            var item = delayed.next();
            if (item.getValue() <= now) {
                scope.oldRegions.addLast(item.getKey());
                delayed.remove();
            }
        }
        if (scope.oldRegions.isEmpty() || scope.outgoing.size() > QUEUE_LIMIT - 64) return;
        Chunk location = scope.oldRegions.peek();
        if (scope.coverage == null) {
            if (scope.coverageRequest == null) {
                scope.coverageRequest = scanRequest(() -> relay.coverage(scope.id, location));
                return;
            }
            if (!scope.coverageRequest.isDone()) return;
            try {
                scope.coverage = scope.coverageRequest.join();
            } catch (CompletionException ex) {
                postponeHistory(scope, now);
                return;
            }
            scope.coverageRequest = null;
            if (scope.coverage.cardinality() == 1024) {
                finishHistoryRegion(scope);
                return;
            }
        }
        scope.historyLoad = loadedRegion(scope, pos, location);
        if (scope.historyLoad == null) {
            if (scope.regionWait == 0) scope.regionWait = now;
            if (now - scope.regionWait > TimeUnit.SECONDS.toNanos(12)) postponeHistory(scope, now);
            return;
        }
        scope.regionWait = 0;
        for (int i = 0; i < 32 && scope.historyIndex < 1024; i++, scope.historyIndex++) {
            int index = scope.historyIndex;
            if (scope.coverage.get(index)) continue;
            Chunk chunk = new Chunk((location.x() << 5) + (index & 31), (location.z() << 5) + (index >> 5));
            if (!scope.outgoing.containsKey(chunk)) snapshot(scope, scope.historyLoad, chunk, true, now);
        }
        if (scope.historyIndex == 1024) {
            finishHistoryRegion(scope);
        }
    }

    private static void postponeHistory(Scope scope, long now) {
        scope.delayedHistory.put(scope.oldRegions.getFirst(), now + TimeUnit.SECONDS.toNanos(30));
        finishHistoryRegion(scope);
    }

    private static void finishHistoryRegion(Scope scope) {
        scope.oldRegions.removeFirst();
        scope.historyIndex = 0;
        scope.regionWait = 0;
        scope.historyLoad = null;
        scope.coverageRequest = null;
        scope.coverage = null;
    }

    private static MapRegion loadedRegion(Scope scope, Position pos, Chunk location) {
        return loadedRegion(scope, pos, location, null);
    }

    private static MapRegion loadedRegion(Scope scope, Position pos, Chunk location, Chunk target) {
        MapProcessor processor = pos.processor();
        MapRegion region = processor.getLeafMapRegion(pos.layer(), location.x(), location.z(), true);
        if (region == null) return null;
        synchronized (region) {
            if (!region.isResting()) return null;
            long pinUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            if (region.getLoadState() == LOADED) {
                var group = target == null ? null : region.getChunk((target.x() >> 2) & 7, (target.z() >> 2) & 7);
                if (group == null || group.getLoadState() == LOADED && !group.getLeafTexture().shouldDownloadFromPBO()) {
                    if (scope.temporarilyLoaded.containsKey(region)) scope.temporarilyLoaded.put(region, pinUntil);
                    return region;
                }
            }
            if (region.canRequestReload_unsynced()) {
                if (Files.isRegularFile(pos.folder().resolve(location.x() + "_" + location.z() + ".zip"))) region.setHasHadTerrain();
                if (!region.isBeingWritten()) scope.temporarilyLoaded.put(region, pinUntil);
                region.setBeingWritten(true);
                processor.getMapSaveLoad().requestLoad(region, "Atlas");
                processor.getMapSaveLoad().setNextToLoadByViewing(region);
            }
        }
        return null;
    }

    private static void releaseReadOnlyRegions(Scope scope, Minecraft client) {
        if (scope.temporarilyLoaded.isEmpty() || client.player == null) return;
        int x = client.player.getBlockX() >> 9;
        int z = client.player.getBlockZ() >> 9;
        long now = System.nanoTime();
        scope.temporarilyLoaded.entrySet().removeIf(entry -> {
            MapRegion region = entry.getKey();
            if (entry.getValue() > now) return false;
            if (scope.historyLoad == region) return false;
            synchronized (region) {
                if (region.getLoadState() != LOADED || !region.isResting()) return false;
                if (Math.abs(region.getRegionX() - x) > 1 || Math.abs(region.getRegionZ() - z) > 1) {
                    region.setBeingWritten(false);
                }
                return true;
            }
        });
    }

    private static MapTile tileAt(MapRegion region, Chunk chunk) {
        MapTileChunk group = region.getChunk((chunk.x() >> 2) & 7, (chunk.z() >> 2) & 7);
        return group == null ? null : group.getTile(chunk.x() & 3, chunk.z() & 3);
    }

    private static Startup loadCheckpoint(Position pos) {
        long cursor = 0;
        try {
            Path file = CHECKPOINTS.resolve(pos.id() + ".state");
            if (Files.isRegularFile(file) && Files.isDirectory(pos.folder())) {
                var previous = Files.readAllLines(file);
                cursor = Long.parseLong(previous.getFirst());
                if (previous.size() > 2 && previous.get(1).equals("true") && previous.get(2).equals(HISTORY_VERSION)) {
                    return new Startup(cursor, true, List.of());
                }
            }
        } catch (IOException | RuntimeException ex) {
            LOG.debug("Could not read the previous map sync checkpoint", ex);
        }
        return new Startup(cursor, false, findSavedRegions(pos.folder()));
    }

    private static List<Chunk> findSavedRegions(Path folder) {
        try (var paths = Files.list(folder)) {
            return paths.map(path -> REGION_FILE.matcher(path.getFileName().toString()))
                    .filter(java.util.regex.Matcher::matches)
                    .map(match -> new Chunk(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2))))
                    .sorted(Comparator.comparingLong(p -> (long) p.x() * p.x() + (long) p.z() * p.z()))
                    .toList();
        } catch (IOException ex) {
            LOG.debug("Could not list saved map regions {}", folder, ex);
            return List.of();
        }
    }

    private static void saveCheckpoint(Scope scope, long now) {
        scope.saving.entrySet().removeIf(entry -> !entry.getKey().isResaving()
                && now - entry.getValue() >= TimeUnit.SECONDS.toNanos(2));
        boolean historyDone = scope.oldRegions.isEmpty() && scope.delayedHistory.isEmpty() && scope.historyRefresh == null
                && scope.outgoing.values().stream().noneMatch(Upload::historical);
        if (!scope.saving.isEmpty() || !scope.imports.isEmpty()
                || scope.cursor == scope.savedCursor && scope.historySaved == historyDone) return;
        long cursor = scope.cursor;
        scope.savedCursor = cursor;
        scope.historySaved = historyDone;
        IO.execute(() -> {
            try {
                Files.createDirectories(CHECKPOINTS);
                Path target = CHECKPOINTS.resolve(scope.id + ".state");
                Path tmp = Files.createTempFile(CHECKPOINTS, "state-", ".tmp");
                try {
                    Files.writeString(tmp, cursor + "\n" + historyDone + "\n" + HISTORY_VERSION + "\n");
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            } catch (IOException ex) {
                LOG.debug("Could not checkpoint map sharing", ex);
            }
        });
    }

    static String hash(byte[] data) {
        return AtlasClient.hash(data);
    }
}
