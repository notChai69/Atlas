package dev.xaeromapsync;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

record AtlasSettings(boolean xaero, Rate xaeroRate, boolean voxy, Rate voxyRate, boolean proxyEnabled, String proxyAddress) {
    private static final Path FILE = AtlasClient.CONFIG.resolve("settings.properties");
    private static volatile AtlasSettings current = new AtlasSettings(true, Rate.NORMAL, true, Rate.NORMAL, false, "");

    enum Rate {
        LIGHT(300, 12, 16, 750, "light"),
        NORMAL(100, 24, 32, 1500, "normal"),
        FAST(50, 36, 64, 2250, "fast"),
        MAXIMUM(25, Relay.LIMIT, Relay.SELECT_LIMIT, 3000, "maximum");

        private final int intervalPercent;
        final int uploadBatch;
        final int downloadBatch;
        final long applyBudget;
        final String label;

        Rate(int intervalPercent, int uploadBatch, int downloadBatch, int applyMicros, String label) {
            this.intervalPercent = intervalPercent;
            this.uploadBatch = uploadBatch;
            this.downloadBatch = downloadBatch;
            this.applyBudget = TimeUnit.MICROSECONDS.toNanos(applyMicros);
            this.label = label;
        }

        long delay(long millis) {
            return TimeUnit.MILLISECONDS.toNanos(millis) * intervalPercent / 100;
        }
    }

    static AtlasSettings current() { return current; }

    static void load() {
        if (!Files.isRegularFile(FILE)) return;
        var values = new Properties();
        try (var reader = Files.newBufferedReader(FILE)) {
            values.load(reader);
            current = new AtlasSettings(enabled(values, "xaero"), rate(values, "xaero.frequency"),
                    enabled(values, "voxy"), rate(values, "voxy.frequency"),
                    Boolean.parseBoolean(values.getProperty("proxy.enabled", "")), values.getProperty("proxy.address", ""));
        } catch (IOException | IllegalArgumentException ex) {
            LoggerFactory.getLogger("Atlas").warn("Could not load Atlas settings", ex);
        }
    }

    void save() throws IOException {
        var values = new Properties();
        values.setProperty("xaero", Boolean.toString(xaero));
        values.setProperty("xaero.frequency", xaeroRate.label);
        values.setProperty("voxy", Boolean.toString(voxy));
        values.setProperty("voxy.frequency", voxyRate.label);
        values.setProperty("proxy.enabled", Boolean.toString(proxyEnabled));
        if (!proxyAddress.isBlank()) values.setProperty("proxy.address", proxyAddress);
        Files.createDirectories(FILE.getParent());
        Path temp = Files.createTempFile(FILE.getParent(), "settings-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temp)) {
                values.store(writer, "Atlas");
            }
            try {
                Files.move(temp, FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temp, FILE, StandardCopyOption.REPLACE_EXISTING);
            }
            current = this;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean enabled(Properties values, String key) {
        return !"false".equalsIgnoreCase(values.getProperty(key, "").trim());
    }

    private static Rate rate(Properties values, String key) {
        String label = values.getProperty(key, "").trim();
        if (label.equalsIgnoreCase("rare")) return Rate.LIGHT;
        for (Rate rate : Rate.values()) if (rate.label.equalsIgnoreCase(label)) return rate;
        return Rate.NORMAL;
    }
}
