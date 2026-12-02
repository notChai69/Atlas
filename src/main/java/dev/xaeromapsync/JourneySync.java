package dev.xaeromapsync;

import dev.xaeromapsync.Relay.Chunk;
import dev.xaeromapsync.Relay.Update;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import journeymap.client.JourneymapClient;
import journeymap.client.io.FileHandler;
import journeymap.client.model.chunk.ChunkMD;
import journeymap.client.model.map.MapType;
import journeymap.client.model.region.RegionCoord;
import journeymap.client.model.region.RegionImageCache;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only bridge for JourneyMap players: downloads the shared Xaero map from the relay and lets
 * JourneyMap render it with its own palette. Nothing is ever uploaded and no write access is requested.
 */
public final class JourneySync {
    private static final Logger LOG = LoggerFactory.getLogger("Atlas/JourneyMap");
    /** sha256("minecraft:overworld\nmw$1338915785\n2147483647"): the surface layer of the shared overworld. */
    static final String OVERWORLD_SCOPE = "66df45b272c6481db3a44b4b9941c306bb77f9078d52ec5f3bae71b5c0d776ae";
    private static final String STATE_FILE = "atlas-journeymap.bin";
    private static final int STATE_VERSION = 1;
    private static final int MAX_DOWNLOADS = 3;
    private static final int READY_LIMIT = 1024;
    private static final int RENDER_BATCH = 128;
    private static final long SAVE_EVERY = TimeUnit.SECONDS.toNanos(20);
    private static final long FLUSH_EVERY = TimeUnit.SECONDS.toNanos(8);
    private static final ExecutorService NETWORK = Executors.newFixedThreadPool(MAX_DOWNLOADS + 1, task -> {
        Thread thread = new Thread(task, "Atlas JourneyMap");
        thread.setDaemon(true);
        return thread;
    });
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Atlas JourneyMap IO");
        thread.setDaemon(true);
        return thread;
    });

    /** Fake chunks visible to JourneyMap's neighbour lookups while Atlas renders (JourneyMap task thread only). */
    private static final ThreadLocal<Long2ObjectMap<ChunkMD>> RENDERING = new ThreadLocal<>();
    private static final LinkedHashMap<Long, ChunkMD> RECENT = new LinkedHashMap<>(1024, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, ChunkMD> eldest) { return size() > 1024; }
    };

    private static Relay relay;
    private static Session session;

    private JourneySync() {}

    record Ready(long key, long revision, JourneyChunk chunk) {}
    record Fetched(List<Ready> chunks, long[] asked) {}
    record Saved(long cursor, long[] pending) {}

    private static final class Session {
        final File worldDir;
        final Path stateFile;
        final ClientLevel level;
        /** region key -> (chunk key -> newest revision not yet drawn). */
        final Long2ObjectMap<Long2LongOpenHashMap> pending = new Long2ObjectOpenHashMap<>();
        final ConcurrentLinkedQueue<Ready> ready = new ConcurrentLinkedQueue<>();
        final AtomicInteger readyCount = new AtomicInteger();
        final AtomicInteger downloads = new AtomicInteger();
        final AtomicBoolean rendering = new AtomicBoolean();
        final List<CompletableFuture<Fetched>> inFlight = new ArrayList<>();
        final Map<Long, Long> requested = new java.util.HashMap<>();
        /** revision -> chunk key for batches in flight. */
        final Long2LongOpenHashMap asking = new Long2LongOpenHashMap();
        CompletableFuture<Saved> startup;
        boolean loaded;
        CompletableFuture<List<Update>> feed;
        long cursor;
        long nextPoll;
        long nextSave;
        long nextFlush;
        long pendingCount;
        long drawn;
        boolean caughtUp;
        boolean dirty;
        volatile boolean closed;

        Session(File worldDir, ClientLevel level) {
            this.worldDir = worldDir;
            this.level = level;
            this.stateFile = worldDir.toPath().resolve(STATE_FILE);
        }
    }

    static void install() {
        relay = new Relay("xaero");
        ClientTickEvents.END_CLIENT_TICK.register(JourneySync::tick);
    }

    /** Called from the ChunkRenderContext mixin on JourneyMap's task thread. */
    public static ChunkMD neighbour(long coord) {
        var map = RENDERING.get();
        return map == null ? null : map.get(coord);
    }

    private static boolean wanted(Minecraft client) {
        if (client.level == null || client.player == null || !AtlasClient.allowedServer(client)) return false;
        if (!client.level.dimension().equals(Level.OVERWORLD)) return false;
        if (!AtlasSettings.current().xaero()) return false;
        var jm = JourneymapClient.getInstance();
        return jm != null && Boolean.TRUE.equals(jm.isMapping());
    }

    private static void tick(Minecraft client) {
        try {
            if (!wanted(client)) {
                stop();
                return;
            }
            File worldDir = FileHandler.getJMWorldDir(client);
            if (worldDir == null) {
                stop();
                return;
            }
            if (session != null && (session.level != client.level || !session.worldDir.equals(worldDir))) stop();
            if (session == null) start(worldDir, client.level);
            run(session, client, System.nanoTime());
        } catch (Throwable ex) {
            LOG.warn("JourneyMap bridge failed, pausing", ex);
            stop();
        }
    }

    private static void start(File worldDir, ClientLevel level) {
        var s = new Session(worldDir, level);
        s.startup = CompletableFuture.supplyAsync(() -> load(s), IO);
        session = s;
    }

    private static void stop() {
        var s = session;
        if (s == null) return;
        session = null;
        s.closed = true;
        if (s.loaded && s.dirty) save(s, true);
        s.ready.clear();
        synchronized (RECENT) {
            RECENT.clear();
        }
        JourneyChunk.clearCaches();
    }

    private static void run(Session s, Minecraft client, long now) {
        if (s.startup != null) {
            if (!s.startup.isDone()) return;
            Saved saved = s.startup.join();
            s.startup = null;
            s.loaded = true;
            s.cursor = saved.cursor();
            long[] p = saved.pending();
            for (int i = 0; i + 2 < p.length; i += 3) addPending(s, (int) p[i], (int) p[i + 1], p[i + 2]);
            if (s.pendingCount > 0) LOG.info("Resuming JourneyMap catch-up: {} chunks left", s.pendingCount);
        }
        receiveFeed(s, now);
        if (s.feed == null && now >= s.nextPoll) poll(s, now);
        collectDownloads(s);
        if (s.readyCount.get() < READY_LIMIT) requestDownloads(s, client);
        scheduleRender(s, now);
        if (s.dirty && now >= s.nextSave) {
            s.nextSave = now + SAVE_EVERY;
            save(s, false);
        }
    }

    // ---- change feed -------------------------------------------------------------------------

    private static void poll(Session s, long now) {
        long cursor = s.cursor;
        s.nextPoll = now + TimeUnit.MILLISECONDS.toNanos(s.caughtUp ? 2000 : 60);
        s.feed = CompletableFuture.supplyAsync(() -> {
            try {
                return relay.changes(OVERWORLD_SCOPE, cursor);
            } catch (IOException | InterruptedException ex) {
                throw new java.util.concurrent.CompletionException(ex);
            }
        }, NETWORK);
    }

    private static void receiveFeed(Session s, long now) {
        if (s.feed == null || !s.feed.isDone()) return;
        try {
            List<Update> changes = s.feed.join();
            for (Update change : changes) {
                if (change.revision() > s.cursor) s.cursor = change.revision();
                if (change.payload().length == 0) continue;
                addPending(s, change.chunk().x(), change.chunk().z(), change.revision());
            }
            boolean was = s.caughtUp;
            s.caughtUp = changes.size() < Relay.SCAN_LIMIT;
            if (!changes.isEmpty()) s.dirty = true;
            if (s.caughtUp && !was && s.pendingCount > 0) {
                LOG.info("JourneyMap catalog ready: {} chunks to draw", s.pendingCount);
            }
        } catch (java.util.concurrent.CompletionException ex) {
            LOG.debug("Atlas relay unavailable for JourneyMap", ex.getCause());
            s.nextPoll = now + TimeUnit.SECONDS.toNanos(15);
        } finally {
            s.feed = null;
        }
    }

    private static long key(int x, int z) {
        return ChunkPos.pack(x, z);
    }

    private static void addPending(Session s, int x, int z, long revision) {
        long region = key(x >> 5, z >> 5);
        var chunks = s.pending.get(region);
        if (chunks == null) s.pending.put(region, chunks = new Long2LongOpenHashMap());
        long old = chunks.put(key(x, z), revision);
        if (old == chunks.defaultReturnValue()) s.pendingCount++;
    }

    private static void donePending(Session s, long chunk, long revision) {
        int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
        long region = key(x >> 5, z >> 5);
        var chunks = s.pending.get(region);
        if (chunks == null) return;
        long current = chunks.get(chunk);
        if (current != revision) return;
        chunks.remove(chunk);
        s.pendingCount--;
        if (chunks.isEmpty()) s.pending.remove(region);
        s.dirty = true;
    }

    // ---- downloads ---------------------------------------------------------------------------

    private static void requestDownloads(Session s, Minecraft client) {
        while (s.downloads.get() < MAX_DOWNLOADS && !s.pending.isEmpty()) {
            List<Long> revisions = new ArrayList<>(Relay.SELECT_LIMIT);
            pickNearest(s, client, revisions);
            if (revisions.isEmpty()) return;
            s.downloads.incrementAndGet();
            ClientLevel level = s.level;
            long[] asked = new long[revisions.size()];
            for (int i = 0; i < asked.length; i++) asked[i] = revisions.get(i);
            var future = CompletableFuture.supplyAsync(() -> {
                try {
                    var out = new ArrayList<Ready>(revisions.size());
                    for (Update update : relay.select(OVERWORLD_SCOPE, revisions)) {
                        if (s.closed) break;
                        if (update.payload().length == 0) continue;
                        try {
                            var chunk = JourneyChunk.decode(level, update.chunk().x(), update.chunk().z(), update.payload());
                            out.add(new Ready(key(update.chunk().x(), update.chunk().z()), update.revision(), chunk));
                        } catch (IOException ex) {
                            LOG.debug("Skipping unreadable Atlas tile {}", update.chunk(), ex);
                        }
                    }
                    return new Fetched(out, asked);
                } catch (IOException | InterruptedException ex) {
                    throw new java.util.concurrent.CompletionException(ex);
                } finally {
                    s.downloads.decrementAndGet();
                }
            }, NETWORK);
            s.inFlight.add(future);
        }
    }

    /** Takes up to one batch from the pending region closest to the player. */
    private static void pickNearest(Session s, Minecraft client, List<Long> revisions) {
        int px = client.player.chunkPosition().x(), pz = client.player.chunkPosition().z();
        long best = 0;
        long bestDistance = Long.MAX_VALUE;
        for (var entry : s.pending.long2ObjectEntrySet()) {
            boolean waiting = true;
            for (long chunk : entry.getValue().keySet()) {
                if (!s.requested.containsKey(chunk)) {
                    waiting = false;
                    break;
                }
            }
            if (waiting) continue;
            long rx = ChunkPos.getX(entry.getLongKey()) * 32L + 16 - px;
            long rz = ChunkPos.getZ(entry.getLongKey()) * 32L + 16 - pz;
            long distance = rx * rx + rz * rz;
            if (distance < bestDistance) {
                bestDistance = distance;
                best = entry.getLongKey();
            }
        }
        if (bestDistance == Long.MAX_VALUE) return;
        for (Long2LongMap.Entry entry : s.pending.get(best).long2LongEntrySet()) {
            if (revisions.size() >= Relay.SELECT_LIMIT) break;
            if (s.requested.putIfAbsent(entry.getLongKey(), entry.getLongValue()) != null) continue;
            revisions.add(entry.getLongValue());
            s.asking.put(entry.getLongValue(), entry.getLongKey());
        }
    }

    private static void collectDownloads(Session s) {
        var it = s.inFlight.iterator();
        while (it.hasNext()) {
            var future = it.next();
            if (!future.isDone()) continue;
            it.remove();
            try {
                Fetched fetched = future.join();
                var got = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                for (Ready ready : fetched.chunks()) {
                    got.add(ready.revision());
                    s.asking.remove(ready.revision());
                    s.ready.add(ready);
                    s.readyCount.incrementAndGet();
                }
                // Missing answers were replaced by newer revisions or could not be read: stop asking for them.
                for (long revision : fetched.asked()) {
                    if (got.contains(revision) || !s.asking.containsKey(revision)) continue;
                    long chunk = s.asking.remove(revision);
                    s.requested.remove(chunk);
                    donePending(s, chunk, revision);
                }
            } catch (java.util.concurrent.CompletionException ex) {
                LOG.debug("Atlas download for JourneyMap failed", ex.getCause());
                s.nextPoll = Math.max(s.nextPoll, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
                s.requested.clear();
                s.asking.clear();
            }
        }
    }

    // ---- rendering ---------------------------------------------------------------------------

    private static void scheduleRender(Session s, long now) {
        if (s.rendering.get()) return;
        boolean flush = s.ready.isEmpty() && s.nextFlush != 0 && now >= s.nextFlush;
        if (s.ready.isEmpty() && !flush) return;
        var jm = JourneymapClient.getInstance();
        s.rendering.set(true);
        try {
            jm.queueOneOff(() -> {
                try {
                    if (!s.closed) render(s);
                } catch (Throwable ex) {
                    LOG.warn("JourneyMap render pass failed", ex);
                } finally {
                    s.rendering.set(false);
                }
            });
        } catch (Exception ex) {
            s.rendering.set(false);
        }
    }

    /** Runs on JourneyMap's task thread, serialized with its own mapping. */
    private static void render(Session s) {
        Minecraft mc = Minecraft.getInstance();
        var jm = JourneymapClient.getInstance();
        var batch = new ArrayList<Ready>();
        var map = new Long2ObjectOpenHashMap<ChunkMD>();
        while (batch.size() < RENDER_BATCH) {
            Ready ready = s.ready.poll();
            if (ready == null) break;
            s.readyCount.decrementAndGet();
            batch.add(ready);
        }
        int drawn = 0;
        List<long[]> finished = new ArrayList<>(batch.size());
        if (!batch.isEmpty()) {
            for (Ready ready : batch) {
                var md = new ChunkMD(ready.chunk(), true, ready.chunk().light);
                map.put(ready.key(), md);
            }
            synchronized (RECENT) {
                for (var entry : RECENT.entrySet()) map.putIfAbsent(entry.getKey().longValue(), entry.getValue());
                for (Ready ready : batch) RECENT.put(ready.key(), map.get(ready.key()));
            }
            RENDERING.set(map);
            try {
                MapType day = MapType.day(Level.OVERWORLD);
                var controller = jm.getChunkRenderController();
                for (Ready ready : batch) {
                    finished.add(new long[] {ready.key(), ready.revision()});
                    if (mc.level != s.level || s.closed) continue;
                    int x = ChunkPos.getX(ready.key()), z = ChunkPos.getZ(ready.key());
                    // Chunks around the player are mapped live by JourneyMap from the real world.
                    if (s.level.getChunkSource().hasChunk(x, z)) continue;
                    RegionCoord region = RegionCoord.fromChunkPos(s.worldDir, day, x, z);
                    if (controller.renderChunk(region, day, map.get(ready.key()))) drawn++;
                }
            } finally {
                RENDERING.remove();
            }
            RegionImageCache.INSTANCE.updateTextures(false, true);
            s.nextFlush = System.nanoTime() + FLUSH_EVERY;
        } else {
            RegionImageCache.INSTANCE.updateTextures(true, true);
            s.nextFlush = 0;
        }
        int count = drawn;
        mc.execute(() -> {
            if (s.closed) return;
            for (long[] done : finished) {
                s.requested.remove(done[0]);
                donePending(s, done[0], done[1]);
            }
            s.drawn += count;
        });
    }

    // ---- state -------------------------------------------------------------------------------

    private static Saved load(Session s) {
        Saved empty = new Saved(0, new long[0]);
        if (!Files.isRegularFile(s.stateFile)) return empty;
        try (var in = new DataInputStream(new GZIPInputStream(Files.newInputStream(s.stateFile)))) {
            if (in.readInt() != STATE_VERSION || !in.readUTF().equals(OVERWORLD_SCOPE)) return empty;
            long cursor = in.readLong();
            int count = in.readInt();
            if (count < 0 || count > 4_000_000) return empty;
            var pending = new long[count * 3];
            for (int i = 0; i < count; i++) {
                pending[i * 3] = in.readInt();
                pending[i * 3 + 1] = in.readInt();
                pending[i * 3 + 2] = in.readLong();
            }
            return new Saved(cursor, pending);
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Ignoring damaged Atlas JourneyMap state, the map will be fetched again", ex);
            return empty;
        }
    }

    private static void save(Session s, boolean now) {
        long cursor = s.cursor;
        var snapshot = new long[(int) s.pendingCount * 3];
        int n = 0;
        for (var region : s.pending.values()) {
            for (Long2LongMap.Entry entry : region.long2LongEntrySet()) {
                if (n + 3 > snapshot.length) break;
                snapshot[n++] = ChunkPos.getX(entry.getLongKey());
                snapshot[n++] = ChunkPos.getZ(entry.getLongKey());
                snapshot[n++] = entry.getLongValue();
            }
        }
        int entries = n / 3;
        s.dirty = false;
        Runnable write = () -> {
            try {
                Path temp = s.stateFile.resolveSibling(STATE_FILE + ".tmp");
                try (var out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(temp)))) {
                    out.writeInt(STATE_VERSION);
                    out.writeUTF(OVERWORLD_SCOPE);
                    out.writeLong(cursor);
                    out.writeInt(entries);
                    for (int i = 0; i < entries; i++) {
                        out.writeInt((int) snapshot[i * 3]);
                        out.writeInt((int) snapshot[i * 3 + 1]);
                        out.writeLong(snapshot[i * 3 + 2]);
                    }
                }
                Files.move(temp, s.stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ex) {
                LOG.warn("Could not save Atlas JourneyMap state", ex);
            }
        };
        if (now) write.run();
        else IO.execute(write);
    }

    // ---- status for the settings screen --------------------------------------------------------

    public static boolean isActive() {
        return session != null;
    }

    public static long remaining() {
        var s = session;
        return s == null ? 0 : s.pendingCount;
    }
}
