package dev.xaeromapsync;

import com.mojang.blaze3d.vertex.VertexConsumer;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import org.joml.Matrix4f;
import xaero.map.MapProcessor;

public final class MapDiagnostics {
    private static final String LANG = "xaeromapsync.diagnostics.";
    private static volatile Area view;
    private static volatile VoxyView voxy;
    private static boolean enabled;

    enum State {
        OUT(0xfff3bd64), IN(0xff70d7ff), WORK(0xfff1a4ff);
        final int color;
        State(int color) { this.color = color; }
    }

    record Area(ClientLevel level, int left, int top, int right, int bottom, int step) {
        boolean contains(int x, int z) {
            return x >= left && x < right && z >= top && z < bottom;
        }

    }

    private record Marker(int x, int z, State state) {}
    record Marks(Marker[] markers, int out, int in, int work) {
        static final Marks EMPTY = new Marks(new Marker[0], 0, 0, 0);
    }
    record VoxyView(Area area, Marks marks, boolean active, long contact, int archive, int checking) {}

    static final class Builder {
        private final Area area;
        private final Long2ByteOpenHashMap entries = new Long2ByteOpenHashMap();

        Builder(Area area) { this.area = area; }

        void add(Relay.Chunk chunk, State state) { add(chunk.x(), chunk.z(), state); }

        void add(int x, int z, State state) {
            long key = key(x, z);
            byte value = (byte) (state.ordinal() + 1);
            if (value > entries.get(key)) entries.put(key, value);
        }

        Marks finish() {
            if (entries.isEmpty()) return Marks.EMPTY;
            var visible = new Long2ByteOpenHashMap();
            var states = State.values();
            int[] counts = new int[states.length];
            int stepMask = -area.step();
            for (var entry : entries.long2ByteEntrySet()) {
                long key = entry.getLongKey();
                byte value = entry.getByteValue();
                counts[value - 1]++;
                int x = (int) (key >> 32), z = (int) key;
                if (!area.contains(x, z)) continue;
                long cell = key(x & stepMask, z & stepMask);
                if (value > visible.get(cell)) visible.put(cell, value);
            }
            var markers = new Marker[visible.size()];
            int i = 0;
            for (var entry : visible.long2ByteEntrySet()) {
                long key = entry.getLongKey();
                markers[i++] = new Marker((int) (key >> 32), (int) key, states[entry.getByteValue() - 1]);
            }
            return new Marks(markers, counts[0], counts[1], counts[2]);
        }

        private static long key(int x, int z) {
            return ((long) x << 32) | Integer.toUnsignedLong(z);
        }
    }

    private MapDiagnostics() {}

    public static boolean enabled() { return enabled; }

    public static void toggle() {
        enabled = !enabled;
        if (!enabled) close();
    }

    public static void close() {
        view = null;
        voxy = null;
    }

    static void publish(VoxyView snapshot) {
        if (view == snapshot.area()) voxy = snapshot;
    }

    static void clearVoxy() { voxy = null; }
    static Area view() { return view; }

    public static final class Overlay {
        private Area area;
        private int layer;
        private long refreshAfter;
        private Marks xaero = Marks.EMPTY;
        private int archive;

        public void draw(MapProcessor processor, int layer, Matrix4f matrix, VertexConsumer target, int originX, int originZ,
                         int width, double left, double top, double right, double bottom) {
            long now = System.nanoTime();
            Area visible = inspect(processor.getWorld(), width, left, top, right, bottom);
            if (area == null || visible.level() != area.level() || this.layer != layer || now >= refreshAfter) {
                area = visible;
                this.layer = layer;
                refreshAfter = now + 150_000_000L;
                xaero = MapSync.diagnosticMarks(processor, layer, area, now);
                archive = MapSync.diagnosticArchive(processor, layer);
            }
            MapDiagnostics.draw(xaero, area.step(), false, target, matrix, originX, originZ, left, top, right, bottom);
            VoxyView lod = currentVoxy(visible);
            if (lod != null) MapDiagnostics.draw(lod.marks(), lod.area().step(), true, target, matrix, originX, originZ, left, top, right, bottom);
        }

        public void legend(GuiGraphicsExtractor graphics, Font font, int y) {
            Area current = view;
            if (area != null && current != null && area.level() == current.level()) {
                MapDiagnostics.legend(graphics, font, y, xaero, currentVoxy(current), current.step(), archive);
            }
        }
    }

    static Area inspect(ClientLevel level, int viewportWidth, double left, double top, double right, double bottom) {
        int chunksPerMark = (int) Math.ceil((right - left) / 16 * 3 / Math.max(1, viewportWidth));
        int step = chunksPerMark <= 1 ? 1 : Integer.highestOneBit(chunksPerMark - 1) * 2;
        int x = (int) Math.floor(left / 16), z = (int) Math.floor(top / 16);
        int endX = (int) Math.ceil(right / 16), endZ = (int) Math.ceil(bottom / 16);
        Area current = view;
        if (current != null && current.level() == level && current.step() == step && current.left() <= x
                && current.top() <= z && current.right() >= endX && current.bottom() >= endZ) return current;
        // Keep terrain just outside the viewport ready for the next pan or zoom.
        view = current = new Area(level, (x & ~15) - 16, (z & ~15) - 16,
                ((endX + 15) & ~15) + 16, ((endZ + 15) & ~15) + 16, step);
        return current;
    }

    static VoxyView currentVoxy(Area area) {
        VoxyView result = voxy;
        return result != null && result.area().level() == area.level() ? result : null;
    }

    static void draw(Marks marks, int step, boolean lod, VertexConsumer target, Matrix4f matrix, int originX, int originZ,
                     double leftBorder, double topBorder, double rightBorder, double bottomBorder) {
        float size = step * 16;
        float stroke = step * 2f;
        for (Marker marker : marks.markers()) {
            int x = marker.x() << 4, z = marker.z() << 4;
            if (x + size <= leftBorder || x >= rightBorder || z + size <= topBorder || z >= bottomBorder) continue;
            float left = x - originX, top = z - originZ;
            float right = left + size, bottom = top + size;
            int color = marker.state().color;
            if (lod) {
                rect(target, matrix, left + stroke, bottom - stroke, right, bottom, color);
                rect(target, matrix, right - stroke, top + stroke, right, bottom - stroke, color);
            } else {
                rect(target, matrix, left, top, right, bottom, color & 0x00ffffff | 0x57000000);
                rect(target, matrix, left, top, right, top + stroke, color);
            }
        }
    }

    static void legend(GuiGraphicsExtractor graphics, Font font, int y, Marks xaero, VoxyView lod, int step, int mapArchive) {
        Marks v = lod == null ? Marks.EMPTY : lod.marks();
        var mapText = Component.translatable(LANG + "xaero", xaero.out(), xaero.in(), xaero.work());
        String status = !AtlasIntegrations.VOXY ? "absent" : !AtlasSettings.current().voxy() ? "off"
                : lod == null || !lod.active() ? "waiting" : lod.contact() == 0 ? "connecting"
                : System.nanoTime() - lod.contact() > 90_000_000_000L ? "waiting" : "live";
        var lodText = Component.translatable(LANG + "voxy", Component.translatable(LANG + status),
                v.out(), v.in(), v.work(), lod == null ? 0 : lod.checking());
        Object lodArchive = !AtlasIntegrations.VOXY || !AtlasSettings.current().voxy() ? "—"
                : lod == null || lod.archive() < 0 ? "…" : lod.archive();
        var archiveText = Component.translatable(LANG + (step == 1 ? "archive" : "archive_grouped"), mapArchive, lodArchive, step);
        int x = 10;
        int textWidth = Math.max(font.width(mapText), Math.max(font.width(lodText), font.width(archiveText)));
        graphics.fill(x - 4, y - 4, x + Math.max(220, textWidth) + 4, y + 42, 0xe9181e25);
        int next = legendKey(graphics, font, x, y, State.OUT, "out");
        next = legendKey(graphics, font, next, y, State.IN, "in");
        legendKey(graphics, font, next, y, State.WORK, "work");
        graphics.text(font, mapText, x, y + 12, 0xffe4edf5);
        graphics.text(font, lodText, x, y + 23, 0xffe4edf5);
        graphics.text(font, archiveText, x, y + 34, 0xffaebac7);
    }

    private static int legendKey(GuiGraphicsExtractor graphics, Font font, int x, int y, State state, String key) {
        var text = Component.translatable(LANG + key);
        graphics.fill(x, y + 1, x + 5, y + 6, state.color);
        graphics.text(font, text, x + 8, y, 0xffe4edf5);
        return x + font.width(text) + 19;
    }

    private static void rect(VertexConsumer buffer, Matrix4f matrix, float left, float top, float right, float bottom, int color) {
        buffer.addVertex(matrix, left, bottom, 0).setColor(color);
        buffer.addVertex(matrix, right, bottom, 0).setColor(color);
        buffer.addVertex(matrix, right, top, 0).setColor(color);
        buffer.addVertex(matrix, left, top, 0).setColor(color);
    }
}
