package dev.xaeromapsync;

import dev.xaeromapsync.Relay.Chunk;
import dev.xaeromapsync.Relay.Update;
import dev.xaeromapsync.Relay.Upload;
import dev.xaeromapsync.mixin.VoxyEngineAccessor;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.RegistryAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class VoxySync {
    private static final Logger LOG = LoggerFactory.getLogger("Atlas Voxy");
    private static final int BUFFER = 192;
    private static final long ARCHIVE_BUDGET = TimeUnit.MILLISECONDS.toNanos(6);
    private static final long VERIFY_BUDGET = TimeUnit.MILLISECONDS.toNanos(18);
    private static final int REMEMBERED = 32_768;
    private static final int COVERAGE_CONCURRENCY = 3;
    private static final Object[] LOCKS = new Object[256];
    private static final ExecutorService UPLOAD_IO = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("Atlas Voxy upload").factory());
    private static final ExecutorService COVERAGE_IO = Executors.newFixedThreadPool(COVERAGE_CONCURRENCY,
            Thread.ofVirtual().name("Atlas Voxy inventory ", 0).factory());
    // The Voxy worker owns these cursors. Native engine instances can change on reconnect.
    private static final LinkedHashMap<String, Directory> DIRECTORIES = new LinkedHashMap<>(8, .75f, true);
    private static final ThreadLocal<Boolean> IMPORTING = ThreadLocal.withInitial(() -> false);
    private static volatile Session active;
    private static volatile Session lastSession;
    private static Relay relay;
    private static Function<Minecraft, String> legacyWorld;

    static {
        Arrays.setAll(LOCKS, unused -> new Object());
    }

    record Bucket(int x, int z) {
        int distance(Bucket other) { return Math.max(Math.abs(x - other.x), Math.abs(z - other.z)); }
    }

    record Section(int x, int y, int z) {
        long key() { return WorldEngine.getWorldSectionId(0, x, y, z); }
        Bucket bucket() { return new Bucket(x >> 5, z >> 5); }
        Chunk wire() { return new Chunk(x & 31, y * 32 + (z & 31)); }
        static Section fromWire(Bucket bucket, Chunk wire) {
            if (wire.x() < 0 || wire.x() > 31 || wire.z() < -8192 || wire.z() > 8191) return null;
            return new Section((bucket.x() << 5) + wire.x(), wire.z() >> 5, (bucket.z() << 5) + (wire.z() & 31));
        }
    }

    record Sample(Section section, long[] voxels, boolean archive, long observed) {}
    record Send(Bucket bucket, String scope, Relay.Batch batch, List<Section> sections, List<String> hashes) {}
    record Sending(Send batch, CompletableFuture<Void> request) {}
    record Coverage(Relay.VoxyInventory inventory, long expires) {}

    static final class ArchiveRange {
        final Bucket bucket;
        final int end;
        int index;
        int child;

        ArchiveRange(Bucket bucket, int start, int end) {
            this.bucket = bucket;
            this.index = start;
            this.end = end;
        }
    }

    static final class Feed {
        final String scope;
        final ArrayDeque<Update> pending = new ArrayDeque<>();
        final ArrayDeque<Update> missing = new ArrayDeque<>();
        long cursor;
        long nextPoll;
        boolean more;

        Feed(String scope) { this.scope = scope; }
    }

    static final class Directory {
        final String scope;
        final LinkedHashMap<Bucket, Feed> feeds = new LinkedHashMap<>(64, 0.75f, true);
        final LinkedHashMap<Bucket, Coverage> archiveCoverage = new LinkedHashMap<>(32, .75f, true);
        VoxyObservations observations;
        Bucket center;
        int radius;
        java.util.Set<Bucket> available = java.util.Set.of();
        long nextCatalog;
        final ArrayDeque<Bucket> distant = new ArrayDeque<>();
        Chunk distantCursor;
        long nextDistantCatalog;

        Directory(String scope) { this.scope = scope; }

        Feed feed(Bucket bucket) {
            Feed feed = feeds.computeIfAbsent(bucket, key -> new Feed(bucketScope(scope, key)));
            if (feeds.size() > 2048) feeds.pollFirstEntry();
            return feed;
        }

        void resetTiming() {
            nextCatalog = 0;
            nextDistantCatalog = 0;
            for (Feed feed : feeds.values()) feed.nextPoll = 0;
        }

        void reopen() {
            resetTiming();
            for (Feed feed : feeds.values()) {
                while (!feed.missing.isEmpty()) feed.pending.addFirst(feed.missing.removeLast());
            }
        }

        void rescan() {
            resetTiming();
            distant.clear();
            distantCursor = null;
            feeds.clear();
        }
    }

    static final class Session {
        final WorldEngine engine;
        final ClientLevel level;
        final String world;
        final String worldScope;
        final RegistryAccess registry;
        final LinkedHashMap<Section, Sample> captured = new LinkedHashMap<>();
        final LinkedHashMap<Section, Long> fingerprints = new LinkedHashMap<>();
        final Long2LongOpenHashMap observed = new Long2LongOpenHashMap();
        final LinkedHashSet<Section> overflow = new LinkedHashSet<>();
        final LinkedHashMap<Section, String> known = new LinkedHashMap<>(256, 0.75f, true);
        final java.util.Set<Section> remoteOwned = ConcurrentHashMap.newKeySet();
        final LongArrayList archiveKeys = new LongArrayList();
        final ArrayDeque<ArchiveRange> archiveRanges = new ArrayDeque<>();
        int archiveChecked;
        final ArrayDeque<Sample> archivedReady = new ArrayDeque<>();
        final ArrayDeque<Sample> preparing = new ArrayDeque<>();
        final ArrayDeque<Send> sends = new ArrayDeque<>();
        Directory directory;
        Sending sending;
        final VoxyCodec codec = new VoxyCodec();
        final Long2IntOpenHashMap verifyPresence = new Long2IntOpenHashMap();
        volatile int radius;
        volatile Bucket center;
        volatile String legacyScope;
        Directory legacy;
        long nextLegacy;
        int downloadTurns;
        long resolveLegacyAfter;
        boolean listedArchives;
        boolean archiveComplete;
        volatile boolean archiveNeedsRescan;
        final AtomicBoolean catchUpRequested = new AtomicBoolean();
        volatile VoxyObservations observations;
        final LinkedHashMap<Bucket, CompletableFuture<Relay.VoxyInventory>> coverageRequests = new LinkedHashMap<>();
        long archiveAfter;
        long recheckAt;
        long uploadAfter;
        long downloadAfter;
        long networkAfter;
        AtlasSettings.Rate rate;
        long lastContact;
        long diagnosticAfter;

        Session(WorldEngine engine, ClientLevel level, String world, RegistryAccess registry, Bucket center) {
            this.engine = engine;
            this.level = level;
            this.world = world;
            this.worldScope = AtlasClient.hash(world.getBytes(StandardCharsets.UTF_8));
            this.registry = registry;
            this.center = center;
            this.radius = renderRadius();
        }

        String scope(Bucket bucket) {
            return bucketScope(worldScope, bucket);
        }

        boolean local(Section section) {
            synchronized (captured) {
                return fingerprints.containsKey(section);
            }
        }

        void remember(Section section, String hash) {
            known.put(section, hash);
            if (known.size() > REMEMBERED) remoteOwned.remove(known.pollFirstEntry().getKey());
        }
    }

    private static String bucketScope(String world, Bucket bucket) {
        return AtlasClient.hash((world + "\n" + bucket.x() + "\n" + bucket.z()).getBytes(StandardCharsets.UTF_8));
    }

    static void install(Function<Minecraft, String> legacyWorldSource) {
        relay = new Relay("voxy");
        legacyWorld = legacyWorldSource;
        ClientTickEvents.END_CLIENT_TICK.register(VoxySync::tick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> flushObservations(lastSession, true));
        Thread.ofVirtual().name("Voxy shared map IO").start(VoxySync::work);
    }

    private static void tick(Minecraft client) {
        if (!AtlasSettings.current().voxy() || !AtlasClient.allowedServer(client)
                || client.level == null || client.player == null || !VoxyConfig.CONFIG.enabled) {
            if (active != null) MapDiagnostics.clearVoxy();
            active = null;
            return;
        }
        var id = WorldIdentifier.of(client.level);
        WorldEngine engine = id == null ? null : id.getNullable();
        if (engine == null || !engine.isLive()) {
            if (active != null) MapDiagnostics.clearVoxy();
            active = null;
            return;
        }
        String world = "voxy-voxel-2\n" + id.key.identifier() + "\n" + id.dimension.identifier() + "\n" + id.biomeSeed;
        var center = new Bucket(client.player.getBlockX() >> 9, client.player.getBlockZ() >> 9);
        Session session = active;
        if (session == null || session.engine != engine || session.level != client.level || !session.world.equals(world)) {
            MapDiagnostics.clearVoxy();
            active = lastSession = session = new Session(engine, client.level, world, client.level.registryAccess(), center);
            LOG.info("Voxy sharing active for {}", Relay.HOST);
        } else {
            session.center = center;
            session.radius = renderRadius();
        }
        long now = System.nanoTime();
        if (now >= session.resolveLegacyAfter) {
            session.resolveLegacyAfter = now + TimeUnit.SECONDS.toNanos(2);
            String name = legacyWorld.apply(client);
            session.legacyScope = name == null ? null : AtlasClient.hash(
                    ("voxy-voxel-1\n" + name + "\n" + id.getLongHash()).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int renderRadius() {
        return Math.clamp((int) Math.ceil(VoxyConfig.CONFIG.sectionRenderDistance) + 1, 1, 128);
    }

    static boolean canCatchUp() {
        Session session = active;
        return session != null && live(session);
    }

    static boolean requestCatchUp() {
        Session session = active;
        if (session == null || !live(session)) return false;
        session.catchUpRequested.set(true);
        return true;
    }

    static boolean isCatchUpPending() {
        Session session = active;
        return session != null && live(session) && session.catchUpRequested.get();
    }

    static boolean cancelCatchUp() {
        Session session = active;
        return session != null && session.catchUpRequested.getAndSet(false);
    }

    public static Object lockFor(WorldEngine engine, int x, int z) {
        Session session = active;
        return session != null && live(session) && session.engine == engine ? stripe(x, z) : null;
    }

    private static Object stripe(int x, int z) {
        return LOCKS[((x >> 1) * 31 + (z >> 1)) & (LOCKS.length - 1)];
    }

    public static void observed(WorldEngine engine, VoxelizedSection voxelized) {
        Session session = active;
        if (session == null || !live(session) || session.engine != engine || IMPORTING.get()
                || voxelized.y < -256 || voxelized.y > 255) return;
        var section = new Section(voxelized.x, voxelized.y, voxelized.z);
        synchronized (session.captured) {
            session.remoteOwned.remove(section);
            Long previous = session.fingerprints.get(section);
            if ((previous == null || previous == 0L) && voxelized.lvl0NonAirCount == 0) {
                session.fingerprints.put(section, 0L);
                if (session.fingerprints.size() > REMEMBERED) session.fingerprints.pollFirstEntry();
                return;
            }
            long fingerprint = 0xcbf29ce484222325L;
            for (int i = 0; i < VoxyCodec.VOXELS; i++) fingerprint = (fingerprint ^ voxelized.section[i]) * 0x100000001b3L;
            if (previous != null && previous == fingerprint) return;
            session.fingerprints.put(section, fingerprint);
            if (session.fingerprints.size() > REMEMBERED) session.fingerprints.pollFirstEntry();
            long now = System.currentTimeMillis() / 1000;
            session.observed.put(section.key(), now);
            session.captured.put(section, new Sample(section, Arrays.copyOf(voxelized.section, VoxyCodec.VOXELS), false, now));
            if (session.captured.size() > BUFFER) {
                var displaced = session.captured.pollFirstEntry();
                session.fingerprints.remove(displaced.getKey());
                session.overflow.add(displaced.getKey());
                if (session.overflow.size() > 8192) {
                    session.overflow.removeFirst();
                    session.archiveNeedsRescan = true;
                }
            }
        }
    }

    private static void work() {
        Session previous = null;
        while (!Thread.currentThread().isInterrupted()) {
            Session session = active;
            try {
                if (previous != session) {
                    flushObservations(previous, true);
                    previous = session;
                }
                if (session != null && live(session)) {
                    if (session.directory == null) {
                        session.directory = reopenDirectory(session.worldScope);
                        if (session.directory.observations == null) session.directory.observations = new VoxyObservations(session.worldScope);
                        session.observations = session.directory.observations;
                    }
                    publishDiagnostics(session, null, null, List.of());
                    process(session);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException ex) {
                if (session != null && live(session)) {
                    LOG.warn("Voxy sharing paused after a cache error", ex);
                    session.networkAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                }
            }
            try {
                long wait = session == null ? 250 : TimeUnit.NANOSECONDS.toMillis(AtlasSettings.current().voxyRate().delay(100));
                Thread.sleep(Math.min(wait, 250));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void flushObservations(Session session, boolean force) {
        if (session == null || session.observations == null) return;
        Long2LongOpenHashMap samples = null;
        synchronized (session.captured) {
            if (!session.observed.isEmpty()) {
                samples = new Long2LongOpenHashMap(session.observed);
                session.observed.clear();
            }
        }
        if (samples != null) session.observations.local(samples);
        session.observations.save(System.nanoTime(), force);
    }

    private static Directory reopenDirectory(String scope) {
        Directory directory = DIRECTORIES.computeIfAbsent(scope, Directory::new);
        if (DIRECTORIES.size() > 8) DIRECTORIES.pollFirstEntry();
        directory.reopen();
        return directory;
    }

    private static void process(Session session) throws InterruptedException {
        long now = System.nanoTime();
        var rate = AtlasSettings.current().voxyRate();
        if (session.networkAfter > now || !live(session)) return;
        flushObservations(session, false);
        boolean catchUp = session.catchUpRequested.getAndSet(false);
        if (session.rate != rate || catchUp) {
            session.rate = rate;
            session.downloadAfter = session.nextLegacy = 0;
            if (catchUp) {
                session.directory.rescan();
                if (session.legacy != null) session.legacy.rescan();
                if (session.archiveComplete) {
                    session.archiveNeedsRescan = true;
                    session.archiveAfter = 0;
                }
            } else {
                session.directory.resetTiming();
                if (session.legacy != null) session.legacy.resetTiming();
            }
        }
        finishCoverage(session, now);
        finishUpload(session, now);
        if (session.archiveAfter <= now) {
            session.archiveAfter = now + rate.delay(100);
            advanceArchive(session, now);
        }
        if (session.sending == null && session.uploadAfter <= now) {
            boolean sent = upload(session, now);
            long interval = session.preparing.isEmpty() && session.archivedReady.isEmpty() ? 1600 : 150;
            if (sent) {
                boolean backlogged = session.sends.size() > 1 || !session.archivedReady.isEmpty()
                        || !session.preparing.isEmpty();
                interval = backlogged ? 300 : 650;
            }
            session.uploadAfter = now + rate.delay(interval);
        }
        try {
            if (session.downloadAfter <= now && live(session)) {
                session.downloadAfter = now + rate.delay(200);
                String legacy = session.legacyScope;
                if (legacy == null) {
                    session.legacy = null;
                } else if (session.legacy == null || !session.legacy.scope.equals(legacy)) {
                    session.legacy = reopenDirectory(legacy);
                    session.nextLegacy = now;
                }
                boolean canReadLegacy = legacy != null && session.sends.size() < 6;
                int turn = ++session.downloadTurns;
                boolean distantTurn = (turn & 3) == 0;
                boolean preferLegacy = (turn & 7) == 0;
                if (distantTurn && downloadDistant(session, canReadLegacy, preferLegacy, now)) return;
                boolean legacyTurn = canReadLegacy && now >= session.nextLegacy && turn % 3 == 0;
                if (legacyTurn && downloadLegacy(session, now)) return;
                if (downloadNearby(session, session.directory, now)) return;
                if (!legacyTurn && canReadLegacy && now >= session.nextLegacy && downloadLegacy(session, now)) return;
                if (!distantTurn) downloadDistant(session, canReadLegacy, preferLegacy, now);
            }
        } catch (IOException ex) {
            LOG.debug("Voxy relay request failed", ex);
            session.downloadAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        }
    }

    private static boolean downloadLegacy(Session session, long now) throws IOException, InterruptedException {
        boolean used = downloadNearby(session, session.legacy, now);
        session.nextLegacy = now + session.rate.delay(used ? 450 : 2400);
        return used;
    }

    private static void finishUpload(Session session, long now) {
        Sending sending = session.sending;
        if (sending == null || !sending.request().isDone()) return;
        session.sending = null;
        try {
            sending.request().join();
            Send sent = session.sends.removeFirst();
            for (int i = 0; i < sent.sections().size(); i++) session.remember(sent.sections().get(i), sent.hashes().get(i));
            Coverage coverage = session.directory.archiveCoverage.get(sent.bucket());
            if (coverage != null && coverage.inventory() != null) for (Upload uploaded : sent.batch().outgoing()) {
                coverage.inventory().acknowledge(uploaded);
            }
            session.lastContact = now;
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof Relay.UploadDenied denied) {
                LOG.debug(denied.getMessage());
                session.uploadAfter = now + TimeUnit.SECONDS.toNanos(denied.delaySeconds());
            } else {
                LOG.debug("Voxy upload failed", ex.getCause());
                session.uploadAfter = now + TimeUnit.SECONDS.toNanos(8);
            }
        }
    }

    private static boolean live(Session session) {
        return active == session && session.engine.isLive() && AtlasSettings.current().voxy();
    }

    private static void publishDiagnostics(Session session, Send sending, Bucket receiving, List<Update> selected) {
        var area = MapDiagnostics.view();
        if (area == null || area.level() != session.level || !live(session)) return;
        long now = System.nanoTime();
        if (sending == null && receiving == null && now < session.diagnosticAfter) return;
        session.diagnosticAfter = now + TimeUnit.MILLISECONDS.toNanos(200);
        if (sending == null && session.sending != null) sending = session.sending.batch();
        var marks = new MapDiagnostics.Builder(area);
        for (Sample sample : session.archivedReady) {
            diagnosticUpload(session, marks, sample, now);
        }
        for (Sample sample : session.preparing) {
            diagnosticUpload(session, marks, sample, now);
        }
        for (Send send : session.sends) {
            for (Upload row : send.batch().outgoing()) {
                diagnosticSection(marks, send.bucket(), row.chunk(),
                        send == sending ? MapDiagnostics.State.WORK : MapDiagnostics.State.OUT);
            }
        }
        int checking = diagnosticPending(marks, session.directory) + diagnosticPending(marks, session.legacy);
        if (receiving != null) for (Update row : selected) {
            diagnosticSection(marks, receiving, row.chunk(), MapDiagnostics.State.WORK);
        }
        var snapshot = new MapDiagnostics.VoxyView(area, marks.finish(), true, session.lastContact,
                session.archiveComplete ? 0 : !session.listedArchives ? -1 : session.archiveKeys.size() - session.archiveChecked, checking);
        if (live(session)) MapDiagnostics.publish(snapshot);
    }

    private static void diagnosticUpload(Session session, MapDiagnostics.Builder marks, Sample sample, long now) {
        Section section = sample.section();
        Coverage coverage = session.directory.archiveCoverage.get(section.bucket());
        if (coverage != null && coverage.expires() > now && coverage.inventory() != null
                && uploadDue(coverage.inventory(), section.wire(), sample.observed())) {
            marks.add(section.x(), section.z(), MapDiagnostics.State.OUT);
        }
    }

    private static int diagnosticPending(MapDiagnostics.Builder marks, Directory directory) {
        if (directory == null) return 0;
        int checking = 0;
        for (var entry : directory.feeds.entrySet()) {
            checking += entry.getValue().pending.size();
            for (Update row : entry.getValue().missing) diagnosticSection(marks, entry.getKey(), row.chunk(), MapDiagnostics.State.IN);
        }
        return checking;
    }

    private static void diagnosticSection(MapDiagnostics.Builder marks, Bucket bucket, Chunk chunk, MapDiagnostics.State state) {
        Section section = Section.fromWire(bucket, chunk);
        if (section != null) marks.add(section.x(), section.z(), state);
    }

    private static boolean upload(Session session, long now) {
        boolean sent = false;
        if (session.sends.isEmpty() && session.preparing.isEmpty()) {
            int limit = session.rate.uploadBatch;
            var samples = new ArrayList<Sample>(limit);
            int archived = Math.min(limit / 3, session.archivedReady.size());
            synchronized (session.captured) {
                int max = limit - archived;
                while (!session.captured.isEmpty() && samples.size() < max / 2)
                    samples.add(session.captured.pollLastEntry().getValue());
                while (!session.captured.isEmpty() && samples.size() < max)
                    samples.add(session.captured.pollFirstEntry().getValue());
            }
            for (int i = 0; i < archived; i++) samples.add(session.archivedReady.removeFirst());
            if (samples.size() < limit) {
                var sections = new ArrayList<Section>();
                synchronized (session.captured) {
                    while (!session.overflow.isEmpty() && sections.size() < limit - samples.size()) {
                        Section section = session.overflow.removeFirst();
                        if (!session.fingerprints.containsKey(section)) sections.add(section);
                    }
                }
                for (Section section : sections) {
                    long[] data = stored(session, section, true);
                    long observed = Math.max(0, session.observations.get(section.key()));
                    if (data != null) samples.add(new Sample(section, data, observed == 0, observed));
                }
            }
            appendArchive(session, samples);
            var unique = new LinkedHashMap<Section, Sample>();
            for (Sample sample : samples) unique.merge(sample.section(), sample,
                    (old, next) -> old.observed() >= next.observed() ? old : next);
            session.preparing.addAll(unique.values());
        }
        if (session.sends.isEmpty() && !session.preparing.isEmpty()) {
            var buckets = new LinkedHashMap<Bucket, List<Sample>>();
            for (int i = session.preparing.size(); i > 0 && live(session); i--) {
                Sample sample = session.preparing.removeFirst();
                Bucket bucket = sample.section().bucket();
                var inventory = archiveCoverage(session, bucket, now);
                if (inventory == null) session.preparing.addLast(sample);
                else if (needsUpload(session, inventory, sample.section(), sample.observed())) {
                    buckets.computeIfAbsent(bucket, unused -> new ArrayList<>()).add(sample);
                }
            }
            for (var entry : buckets.entrySet()) {
                var uploads = new ArrayList<Upload>();
                var sections = new ArrayList<Section>();
                var hashes = new ArrayList<String>();
                for (Sample sample : entry.getValue()) {
                    try {
                        byte[] payload = session.codec.encode(sample.voxels(), session.engine.getMapper());
                        String hash = AtlasClient.hash(payload);
                        uploads.add(new Upload(sample.section().wire(), payload, sample.archive(), sample.observed()));
                        sections.add(sample.section());
                        hashes.add(hash);
                    } catch (IOException ex) {
                        LOG.debug("Could not encode Voxy section {}", sample.section(), ex);
                    }
                }
                if (!uploads.isEmpty()) {
                    var bucket = entry.getKey();
                    session.sends.add(new Send(bucket, session.scope(bucket), new Relay.Batch(UUID.randomUUID().toString(), uploads), sections, hashes));
                }
            }
        }
        if (!session.sends.isEmpty() && live(session)) {
            Send send = session.sends.getFirst();
            publishDiagnostics(session, send, null, List.of());
            session.sending = new Sending(send, CompletableFuture.runAsync(() -> {
                if (!live(session)) throw new CompletionException(new IOException("Voxy sharing paused"));
                try {
                    relay.uploadVoxy(send.scope(), send.batch(), session.worldScope, new Chunk(send.bucket().x(), send.bucket().z()));
                } catch (IOException ex) {
                    throw new CompletionException(ex);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(ex);
                }
            }, UPLOAD_IO));
            sent = true;
        }
        return sent;
    }

    private static void appendArchive(Session session, List<Sample> samples) {
        while (!session.archivedReady.isEmpty() && samples.size() < session.rate.uploadBatch) {
            samples.add(session.archivedReady.removeFirst());
        }
    }

    private static void advanceArchive(Session session, long now) {
        if (session.archiveComplete) {
            if (!session.archiveNeedsRescan && (session.recheckAt == 0 || System.currentTimeMillis() / 1000 < session.recheckAt)) return;
            session.archiveNeedsRescan = false;
            session.recheckAt = 0;
            session.archiveComplete = session.listedArchives = false;
            session.archiveKeys.clear();
            session.archiveRanges.clear();
            session.archiveChecked = 0;
        }
        if (!session.listedArchives) {
            session.listedArchives = true;
            session.engine.acquireRef();
            try {
                ((VoxyEngineAccessor) (Object) session.engine).sharedMapStorage().iteratePositions(0, (long key) -> session.archiveKeys.add(key));
            } catch (RuntimeException ex) {
                LOG.debug("Could not enumerate all Voxy archive sections", ex);
                session.archiveKeys.clear();
                session.listedArchives = false;
                session.archiveAfter = now + TimeUnit.SECONDS.toNanos(5);
                return;
            } finally {
                session.engine.releaseRef();
            }
            Bucket center = session.center;
            session.archiveKeys.unstableSort((long left, long right) -> compareArchive(left, right, center));
            for (int start = 0; start < session.archiveKeys.size();) {
                Bucket bucket = archiveBucket(session.archiveKeys.getLong(start));
                int end = start + 1;
                while (end < session.archiveKeys.size() && bucket.equals(archiveBucket(session.archiveKeys.getLong(end)))) end++;
                session.archiveRanges.addLast(new ArchiveRange(bucket, start, end));
                start = end;
            }
            LOG.info("Checking {} stored Voxy sections for missing uploads", session.archiveKeys.size());
        }
        var presence = session.verifyPresence;
        presence.clear();
        long deadline = System.nanoTime() + ARCHIVE_BUDGET;
        int remaining = session.archiveRanges.size();
        for (int i = 0; i < 2048 && remaining > 0 && live(session)
                && session.archivedReady.size() < session.rate.uploadBatch * 2 && System.nanoTime() < deadline; i++) {
            ArchiveRange range = session.archiveRanges.getFirst();
            var coverage = archiveCoverage(session, range.bucket, now);
            if (coverage == null) {
                session.archiveRanges.addLast(session.archiveRanges.removeFirst());
                remaining--;
                continue;
            }
            long key = session.archiveKeys.getLong(range.index);
            int child = range.child;
            Section section = new Section(WorldEngine.getX(key) * 2 + (child & 1),
                    WorldEngine.getY(key) * 2 + (child >> 2), WorldEngine.getZ(key) * 2 + ((child >> 1) & 1));
            long observed = Math.max(0, session.observations.get(section.key()));
            if (needsUpload(session, coverage, section, observed) && localTerrainPresent(session, section, presence)) {
                long[] voxels = stored(session, section, true);
                if (voxels != null) session.archivedReady.add(new Sample(section, voxels, true, observed));
            }
            if (++range.child == 8) {
                range.child = 0;
                session.archiveChecked++;
                if (++range.index == range.end) {
                    session.archiveRanges.removeFirst();
                    remaining--;
                }
            }
        }
        session.archiveComplete = session.archiveRanges.isEmpty();
        if (session.archiveComplete) LOG.info("Finished checking the stored Voxy archive");
    }

    private static boolean needsUpload(Session session, Relay.VoxyInventory inventory, Section section, long observed) {
        Chunk chunk = section.wire();
        if (uploadDue(inventory, chunk, observed)) return true;
        if (observed > inventory.previous(chunk)) {
            long retry = inventory.published(chunk) + inventory.refreshAge() + 2;
            if (session.recheckAt == 0 || retry < session.recheckAt) session.recheckAt = retry;
        }
        return false;
    }

    private static boolean uploadDue(Relay.VoxyInventory inventory, Chunk chunk, long observed) {
        long previous = inventory.previous(chunk);
        return previous < 0 || observed > previous && inventory.now() - inventory.published(chunk) >= inventory.refreshAge();
    }

    private static void finishCoverage(Session session, long now) {
        var cache = session.directory.archiveCoverage;
        var pending = session.coverageRequests.entrySet().iterator();
        while (pending.hasNext()) {
            var entry = pending.next();
            Bucket bucket = entry.getKey();
            var request = entry.getValue();
            if (!request.isDone()) continue;
            pending.remove();
            try {
                cache.put(bucket, new Coverage(request.join(), now + TimeUnit.MINUTES.toNanos(5)));
                session.lastContact = now;
            } catch (CompletionException ex) {
                LOG.debug("Could not check server's Voxy archive coverage", ex.getCause());
                cache.put(bucket, new Coverage(null, now + TimeUnit.SECONDS.toNanos(8)));
            }
            if (cache.size() > 48) cache.pollFirstEntry();
        }
    }

    private static Relay.VoxyInventory archiveCoverage(Session session, Bucket bucket, long now) {
        Coverage current = session.directory.archiveCoverage.get(bucket);
        if (current != null && now < current.expires()) return current.inventory();
        if (session.coverageRequests.size() >= COVERAGE_CONCURRENCY
                || session.coverageRequests.containsKey(bucket)) return null;
        session.coverageRequests.put(bucket, CompletableFuture.supplyAsync(() -> {
            if (!live(session)) throw new CompletionException(new IOException("Voxy sharing paused"));
            try {
                return relay.voxyInventory(session.scope(bucket));
            } catch (IOException ex) {
                throw new CompletionException(ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CompletionException(ex);
            }
        }, COVERAGE_IO));
        return null;
    }

    private static int archiveDistance(long section, Bucket center) {
        return Math.max(Math.abs((WorldEngine.getX(section) >> 4) - center.x()),
                Math.abs((WorldEngine.getZ(section) >> 4) - center.z()));
    }

    private static Bucket archiveBucket(long section) {
        return new Bucket(WorldEngine.getX(section) >> 4, WorldEngine.getZ(section) >> 4);
    }

    private static int compareArchive(long left, long right, Bucket center) {
        int byDistance = Integer.compare(archiveDistance(left, center), archiveDistance(right, center));
        if (byDistance != 0) return byDistance;
        int byBucketX = Integer.compare(WorldEngine.getX(left) >> 4, WorldEngine.getX(right) >> 4);
        if (byBucketX != 0) return byBucketX;
        return Integer.compare(WorldEngine.getZ(left) >> 4, WorldEngine.getZ(right) >> 4);
    }

    private static boolean downloadNearby(Session session, Directory directory, long now) throws IOException, InterruptedException {
        Bucket center = session.center;
        int radius = session.radius;
        boolean queried = false;
        boolean legacy = directory != session.directory;
        if (!center.equals(directory.center) || directory.radius != radius || now >= directory.nextCatalog) {
            directory.available = new LinkedHashSet<>(relay.voxyCatalog(directory.scope, new Chunk(center.x(), center.z()), radius).stream()
                    .map(chunk -> new Bucket(chunk.x(), chunk.z()))
                    .filter(bucket -> bucket.distance(center) <= radius)
                    .toList());
            directory.center = center;
            directory.radius = radius;
            directory.nextCatalog = now + session.rate.delay(legacy ? 45_000 : 12_000);
            session.lastContact = System.nanoTime();
            queried = true;
        }
        Bucket selected = null;
        Feed feed = null;
        long priority = Long.MIN_VALUE;
        for (Bucket bucket : directory.available) {
            Feed other = directory.feed(bucket);
            int distance = bucket.distance(center);
            boolean queued = !other.missing.isEmpty() || !other.pending.isEmpty();
            if (!queued && other.nextPoll > now) continue;
            long rank = queued ? TimeUnit.MINUTES.toNanos(3) - TimeUnit.SECONDS.toNanos(distance)
                    : other.nextPoll == 0 ? TimeUnit.SECONDS.toNanos(30 - distance)
                    : now - other.nextPoll - TimeUnit.SECONDS.toNanos(distance);
            if (rank > priority) {
                selected = bucket;
                feed = other;
                priority = rank;
            }
        }
        return feed == null || !live(session) ? queried : downloadBucket(session, directory, selected, feed, now);
    }

    private static boolean downloadDistant(Session session, boolean canReadLegacy, boolean preferLegacy, long now)
            throws IOException, InterruptedException {
        if (canReadLegacy && preferLegacy && downloadDistant(session, session.legacy, now)) return true;
        if (downloadDistant(session, session.directory, now)) return true;
        return canReadLegacy && !preferLegacy && downloadDistant(session, session.legacy, now);
    }

    private static boolean downloadDistant(Session session, Directory directory, long now)
            throws IOException, InterruptedException {
        boolean listed = false;
        boolean needsPage = directory.distant.isEmpty()
                || directory.distantCursor != null && directory.distant.size() <= 16;
        if (needsPage && now >= directory.nextDistantCatalog) {
            var page = relay.voxyWorldCatalog(directory.scope, directory.distantCursor);
            session.lastContact = System.nanoTime();
            page.stream().map(bucket -> new Bucket(bucket.x(), bucket.z()))
                    .sorted(java.util.Comparator.comparing(directory.available::contains))
                    .forEach(directory.distant::addLast);
            if (page.size() == Relay.WORLD_CATALOG_PAGE) {
                directory.distantCursor = page.getLast();
            } else {
                directory.distantCursor = null;
                directory.nextDistantCatalog = now + session.rate.delay(120_000);
            }
            listed = true;
        }
        while (!directory.distant.isEmpty() && live(session)) {
            Bucket bucket = directory.distant.getFirst();
            Feed feed = directory.feed(bucket);
            if (!feed.more && feed.pending.isEmpty() && feed.missing.isEmpty() && now < feed.nextPoll) {
                directory.distant.removeFirst();
                continue;
            }
            boolean used = downloadBucket(session, directory, bucket, feed, now);
            directory.distant.removeFirst();
            if (feed.more || !feed.pending.isEmpty() || !feed.missing.isEmpty()) directory.distant.addLast(bucket);
            return used || listed;
        }
        return listed;
    }

    private static boolean downloadBucket(Session session, Directory directory, Bucket selected, Feed feed, long now)
            throws IOException, InterruptedException {
        boolean legacy = directory != session.directory;
        if (feed.pending.isEmpty() && feed.missing.isEmpty()) {
            var manifest = relay.changes(feed.scope, feed.cursor);
            session.lastContact = System.nanoTime();
            if (!manifest.isEmpty()) feed.cursor = manifest.getLast().revision();
            for (Update row : manifest) if (row.payload().length == 32) feed.pending.addLast(row);
            feed.more = manifest.size() == Relay.SCAN_LIMIT;
            feed.nextPoll = now + session.rate.delay(feed.more || !feed.pending.isEmpty()
                    ? 300 : 8000 + selected.distance(session.center) * 4000L);
            if (feed.pending.isEmpty()) return true;
        }
        int limit = session.rate.downloadBatch;
        verifyMissing(session, feed, selected, legacy, limit);
        var requested = new ArrayList<Long>();
        var selectedRows = new ArrayList<Update>();
        while (!feed.missing.isEmpty() && requested.size() < limit) {
            Update row = feed.missing.removeFirst();
            Section section = Section.fromWire(selected, row.chunk());
            if (section == null || session.local(section) || legacy && session.remoteOwned.contains(section)) continue;
            requested.add(row.revision());
            selectedRows.add(row);
        }
        if (requested.isEmpty()) return true;
        boolean finished = false;
        try {
            if (!live(session)) return true;
            publishDiagnostics(session, null, selected, selectedRows);
            List<Update> payloads = relay.select(feed.scope, requested);
            session.lastContact = System.nanoTime();
            if (!legacy && !payloads.isEmpty() && (!feed.missing.isEmpty() || !feed.pending.isEmpty())) {
                session.downloadAfter = now + session.rate.delay(100);
            }
            var migrated = legacy ? new ArrayList<Upload>() : null;
            for (Update row : payloads) {
                if (!live(session) || legacy && !directory.scope.equals(session.legacyScope)) return true;
                Section section = Section.fromWire(selected, row.chunk());
                if (section != null && importSection(session, section, row.payload(), legacy) && legacy) {
                    migrated.add(new Upload(row.chunk(), row.payload(), true));
                }
            }
            if (migrated != null) {
                int batch = session.rate.uploadBatch;
                for (int offset = 0; offset < migrated.size(); offset += batch) {
                    var entries = List.copyOf(migrated.subList(offset, Math.min(offset + batch, migrated.size())));
                    session.sends.add(new Send(selected, session.scope(selected),
                            new Relay.Batch(UUID.randomUUID().toString(), entries), List.of(), List.of()));
                }
            }
            finished = true;
            return true;
        } finally {
            if (!finished) {
                for (int i = selectedRows.size() - 1; i >= 0; i--) feed.pending.addFirst(selectedRows.get(i));
            }
        }
    }

    private static void verifyMissing(Session session, Feed feed, Bucket bucket, boolean legacy, int limit) {
        long deadline = System.nanoTime() + VERIFY_BUDGET;
        var presence = session.verifyPresence;
        presence.clear();
        while (!feed.pending.isEmpty() && feed.missing.size() < limit * 2 && live(session)
                && System.nanoTime() < deadline) {
            Update row = feed.pending.getFirst();
            Section section = Section.fromWire(bucket, row.chunk());
            if (section != null && !session.local(section)) {
                boolean owned = session.remoteOwned.contains(section);
                String known = session.known.get(section);
                if ((!legacy || !owned) && (known == null || !known.equals(HexFormat.of().formatHex(row.payload())))) {
                    if (owned || !localTerrainPresent(session, section, presence)) feed.missing.addLast(row);
                }
            }
            feed.pending.removeFirst();
        }
    }

    private static boolean localTerrainPresent(Session session, Section section, Long2IntOpenHashMap presence) {
        int x = section.x() >> 1, y = section.y() >> 1, z = section.z() >> 1;
        long key = WorldEngine.getWorldSectionId(0, x, y, z);
        int occupied = presence.computeIfAbsent(key, unused -> occupiedChildren(session, x, y, z));
        return (occupied & (1 << WorldSection.getChildIndex(section.x(), section.y(), section.z()))) != 0;
    }

    private static int occupiedChildren(Session session, int x, int y, int z) {
        synchronized (stripe(x << 1, z << 1)) {
            session.engine.acquireRef();
            try {
                var base = session.engine.acquireIfExists(0, x, y, z);
                if (base == null) return 0;
                try {
                    int nonAir = base.getNonEmptyBlockCount();
                    if (nonAir == 0) return 0;
                    if (nonAir == 32 * 32 * 32) return 255;
                    long[] data = base._unsafeGetRawDataArray();
                    int mask = 0;
                    for (int child = 0; child < 8; child++) {
                        if (occupiedChild(data, child)) mask |= 1 << child;
                    }
                    return mask;
                } finally {
                    base.release();
                }
            } finally {
                session.engine.releaseRef();
            }
        }
    }

    private static boolean occupiedChild(long[] data, int child) {
        int x = (child & 1) << 4, y = (child >> 2) << 4, z = ((child >> 1) & 1) << 4;
        for (int dy = 0; dy < 16; dy++) {
            for (int dz = 0; dz < 16; dz++) {
                int offset = WorldSection.getIndex(x, y + dy, z + dz);
                for (int dx = 0; dx < 16; dx++) if (!Mapper.isAir(data[offset + dx])) return true;
            }
        }
        return false;
    }

    private static final long[] HAS_TERRAIN = new long[0];

    private static long[] stored(Session session, Section section, boolean copy) {
        synchronized (stripe(section.x(), section.z())) {
            session.engine.acquireRef();
            try {
                var base = session.engine.acquireIfExists(0, section.x() >> 1, section.y() >> 1, section.z() >> 1);
                if (base == null) return null;
                try {
                    if (base.getNonEmptyBlockCount() == 0) return null;
                    long[] data = base._unsafeGetRawDataArray();
                    int x0 = (section.x() & 1) << 4;
                    int y0 = (section.y() & 1) << 4;
                    int z0 = (section.z() & 1) << 4;
                    long[] voxels = copy ? new long[VoxyCodec.VOXELS] : HAS_TERRAIN;
                    boolean found = false;
                    for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) {
                        int offset = WorldSection.getIndex(x0, y0 + y, z0 + z);
                        if (copy) System.arraycopy(data, offset, voxels, (y << 8) | (z << 4), 16);
                        if (!found) for (int x = 0; x < 16; x++) {
                            if (!Mapper.isAir(data[offset + x])) {
                                if (!copy) return HAS_TERRAIN;
                                found = true;
                                break;
                            }
                        }
                    }
                    return found ? voxels : null;
                } finally {
                    base.release();
                }
            } finally {
                session.engine.releaseRef();
            }
        }
    }

    private static boolean importSection(Session session, Section section, byte[] payload, boolean legacy) {
        synchronized (stripe(section.x(), section.z())) {
            boolean remoteOwned = session.remoteOwned.contains(section);
            if (!live(session) || session.local(section) || legacy && remoteOwned
                    || !remoteOwned && stored(session, section, false) != null) return false;
            session.engine.acquireRef();
            try {
                var mapper = session.engine.getMapper();
                var voxels = session.codec.decode(payload, mapper, session.registry).setPosition(section.x(), section.y(), section.z());
                if (voxels.lvl0NonAirCount != 0 || remoteOwned) {
                    WorldVoxilizedSectionMipper.mipSection(voxels, mapper);
                    IMPORTING.set(true);
                    try {
                        WorldUpdater.insertUpdate(session.engine, voxels);
                    } finally {
                        IMPORTING.remove();
                    }
                    session.remoteOwned.add(section);
                }
                session.remember(section, AtlasClient.hash(payload));
                return voxels.lvl0NonAirCount != 0;
            } catch (IOException ex) {
                LOG.debug("Could not import Voxy section {}", section, ex);
                return false;
            } finally {
                session.engine.releaseRef();
            }
        }
    }

}
