package dev.xaeromapsync;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.slf4j.LoggerFactory;

final class VoxyObservations {
    private static final int MAGIC = 0x41564f31;
    private final Path file;
    private final Long2LongOpenHashMap times = new Long2LongOpenHashMap();
    private boolean dirty;
    private long nextSave;

    VoxyObservations(String world) {
        file = AtlasClient.CONFIG.resolve("voxy").resolve(world + ".observations");
        if (!Files.isRegularFile(file)) return;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) throw new IOException("Invalid Voxy observations");
            long bytes = Files.size(file) - 4;
            if (bytes % 16 != 0) throw new IOException("Truncated Voxy observations");
            for (long i = 0; i < bytes / 16; i++) times.put(in.readLong(), in.readLong());
        } catch (IOException ex) {
            times.clear();
            LoggerFactory.getLogger("Atlas Voxy").warn("Could not read Voxy observations", ex);
        }
    }

    synchronized long get(long section) { return times.get(section); }

    synchronized void local(Long2LongOpenHashMap updates) {
        for (var entry : updates.long2LongEntrySet()) {
            long key = entry.getLongKey(), value = entry.getLongValue();
            if (value <= times.get(key)) continue;
            times.put(key, value);
            dirty = true;
        }
    }

    synchronized void save(long now, boolean force) {
        if (!dirty || !force && now < nextSave) return;
        nextSave = now + 20_000_000_000L;
        Path temp = null;
        try {
            Files.createDirectories(file.getParent());
            temp = Files.createTempFile(file.getParent(), "observed-", ".tmp");
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                out.writeInt(MAGIC);
                for (var entry : times.long2LongEntrySet()) {
                    out.writeLong(entry.getLongKey());
                    out.writeLong(entry.getLongValue());
                }
            }
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } catch (IOException ex) {
            LoggerFactory.getLogger("Atlas Voxy").warn("Could not save Voxy observations", ex);
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
    }
}
