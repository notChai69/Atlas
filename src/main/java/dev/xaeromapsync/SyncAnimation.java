package dev.xaeromapsync;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.xaeromapsync.Relay.Chunk;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import org.joml.Matrix4f;
import xaero.map.MapProcessor;
import xaero.map.region.MapTileChunk;
import xaero.map.region.texture.LeafRegionTexture;
import xaero.map.region.texture.RegionTexture;
import xaero.map.world.MapDimension;

public final class SyncAnimation {
    private static final long DURATION = 1_650_000_000L;
    private static final long WAIT_LIMIT = 25_000_000_000L;
    private static final long WORLD_BATCH_WINDOW = 100_000_000L;
    private static final int WORLD_BATCH_SPAN = 8;
    private static final int[] NEIGHBOR_X = {-1, 1, 0, 0};
    private static final int[] NEIGHBOR_Z = {0, 0, -1, 1};
    private static final int CAPACITY = 2048;
    // Match Xaero's empty terrain so a masked arrival is invisible before the reveal.
    private static final int MASK = 0xff000000;
    private static final LinkedHashMap<Key, Arrival> ARRIVALS = new LinkedHashMap<>();

    record Key(MapProcessor processor, MapDimension dimension, int layer, Chunk chunk) {}

    static final class Arrival {
        final WeakReference<LeafRegionTexture> originalTexture;
        final int originalVersion;
        final boolean unexplored;
        final long queuedAt;
        long drawnAt;
        long worldDrawnAt;
        long worldReadyAt;
        long worldSeenAt;
        WorldBatch worldBatch;

        Arrival(LeafRegionTexture texture, int originalVersion, boolean unexplored, long queuedAt) {
            this.originalTexture = new WeakReference<>(texture);
            this.originalVersion = originalVersion;
            this.unexplored = unexplored;
            this.queuedAt = queuedAt;
        }
    }

    static void add(Chunk chunk, MapProcessor processor, int layer, LeafRegionTexture texture, int oldVersion,
                    boolean unexplored, long now) {
        var key = new Key(processor, texture.getRegion().getDim(), layer, chunk);
        Arrival pending = ARRIVALS.get(key);
        if (pending != null && pending.unexplored) return;
        ARRIVALS.put(key, new Arrival(texture, oldVersion, unexplored, now));
        if (ARRIVALS.size() > CAPACITY) ARRIVALS.pollFirstEntry();
    }

    public static boolean hasArrivals() {
        return AtlasSettings.current().xaero() && !ARRIVALS.isEmpty();
    }

    static void clear() {
        ARRIVALS.clear();
    }

    public static final class WorldFrame {
        private final HashMap<Long, DrawnTexture> tiles = new HashMap<>();
        private final ArrayList<Key> ready = new ArrayList<>();
        private int tileSize;

        private record DrawnTexture(RegionTexture<?> texture, int originX, int originZ) {}

        public void clear() {
            tiles.clear();
            ready.clear();
            tileSize = 0;
        }

        public void record(RegionTexture<?> texture, int x, int z, int size, int offsetX, int offsetZ) {
            tileSize = size;
            tiles.put(key(x, z), new DrawnTexture(texture, x - offsetX * size, z - offsetZ * size));
        }

        boolean containsTerrain(Arrival arrival, int x, int z) {
            if (tileSize == 0) return false;
            DrawnTexture quad = tiles.get(key(Math.floorDiv(x, tileSize) * tileSize, Math.floorDiv(z, tileSize) * tileSize));
            if (quad == null || !quad.texture().isUploaded()) return false;
            if (quad.texture() instanceof LeafRegionTexture leaf) return isNewTexture(arrival, leaf);
            if (!arrival.unexplored) {
                LeafRegionTexture source = arrival.originalTexture.get();
                return source != null && isNewTexture(arrival, source);
            }
            int level = quad.texture().getRegion().getLevel();
            int u = (x + 8 - quad.originX()) >> level;
            int v = (z + 8 - quad.originZ()) >> level;
            return u >= 0 && u < 64 && v >= 0 && v < 64 && quad.texture().getHeight(u, v) != 32767;
        }

        private static long key(int x, int z) {
            return (long) x << 32 | Integer.toUnsignedLong(z);
        }
    }

    private static boolean isNewTexture(Arrival arrival, LeafRegionTexture texture) {
        return texture != arrival.originalTexture.get() || texture.getTextureVersion() != arrival.originalVersion;
    }

    public static void terrainDrawn(MapProcessor processor, MapTileChunk group) {
        if (ARRIVALS.isEmpty()) return;
        LeafRegionTexture texture = group.getLeafTexture();
        if (texture.getGlColorTexture() == null || !texture.isUploaded()) return;
        var region = group.getInRegion();
        int layer = region.getCaveLayer();
        int x = group.getX() << 2;
        int z = group.getZ() << 2;
        for (int dx = 0; dx < 4; dx++) {
            for (int dz = 0; dz < 4; dz++) {
                var arrival = ARRIVALS.get(new Key(processor, region.getDim(), layer, new Chunk(x + dx, z + dz)));
                if (arrival != null && arrival.drawnAt == 0 && isNewTexture(arrival, texture)) {
                    arrival.drawnAt = System.nanoTime();
                }
            }
        }
    }

    public static void render(MapProcessor processor, int layer, PoseStack pose, VertexConsumer buffer, int originX, int originZ,
                              int minX, int minZ, int maxX, int maxZ) {
        paint(processor, layer, pose.last().pose(), buffer, originX, originZ,
                (long) minX * 64, (long) minZ * 64, ((long) maxX + 1) * 64, ((long) maxZ + 1) * 64, null);
    }

    public static void renderWorld(MapProcessor processor, int layer, Matrix4f matrix, VertexConsumer buffer,
                                   int originX, int originZ, double left, double top, double right, double bottom, WorldFrame frame) {
        paint(processor, layer, matrix, buffer, originX, originZ, left, top, right, bottom, frame);
    }

    private static void paint(MapProcessor processor, int layer, Matrix4f matrix, VertexConsumer buffer,
                              int originX, int originZ, double leftBorder, double topBorder, double rightBorder, double bottomBorder,
                              WorldFrame frame) {
        if (ARRIVALS.isEmpty()) return;
        long now = System.nanoTime();
        MapDimension dimension = processor.getMapWorld().getCurrentDimension();
        var iterator = ARRIVALS.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Key key = entry.getKey();
            Arrival arrival = entry.getValue();
            if ((!AtlasIntegrations.MINIMAP || finished(now, arrival, arrival.drawnAt))
                    && finished(now, arrival, arrival.worldDrawnAt)) {
                iterator.remove();
                continue;
            }
            if (key.processor() != processor || key.dimension() != dimension || key.layer() != layer) continue;
            int x = key.chunk().x() << 4;
            int z = key.chunk().z() << 4;
            if (x + 16 <= leftBorder || x >= rightBorder || z + 16 <= topBorder || z >= bottomBorder) continue;
            long start = frame == null ? arrival.drawnAt : arrival.worldDrawnAt;
            if (finished(now, arrival, start)) continue;
            float left = x - originX;
            float top = z - originZ;
            if (frame != null && start == 0) {
                if (arrival.worldReadyAt == 0 && frame.containsTerrain(arrival, x, z)) {
                    arrival.worldReadyAt = now;
                }
                arrival.worldSeenAt = now;
                if (arrival.worldReadyAt != 0 && now - arrival.worldReadyAt >= WORLD_BATCH_WINDOW) {
                    frame.ready.add(key);
                } else if (arrival.unexplored) {
                    rect(buffer, matrix, left, top, left + 16, top + 16, MASK);
                }
                continue;
            }
            if (start == 0) {
                if (arrival.unexplored) rect(buffer, matrix, left, top, left + 16, top + 16, MASK);
                continue;
            }
            float time = (now - start) / (float) DURATION;
            if (frame != null && arrival.worldBatch != null) {
                arrival.worldBatch.draw(buffer, matrix, originX, originZ, now, time);
            } else {
                drawReveal(buffer, matrix, left, top, time, arrival.unexplored);
            }
        }
        if (frame != null) {
            for (Key key : frame.ready) {
                Arrival arrival = ARRIVALS.get(key);
                if (arrival.worldDrawnAt != 0) continue;
                WorldBatch batch = startWorldBatch(key, arrival, now);
                if (batch != null) batch.draw(buffer, matrix, originX, originZ, now, 0);
                else drawReveal(buffer, matrix, (key.chunk().x() << 4) - originX,
                        (key.chunk().z() << 4) - originZ, 0, arrival.unexplored);
            }
            frame.ready.clear();
        }
    }

    private static WorldBatch startWorldBatch(Key key, Arrival first, long now) {
        first.worldDrawnAt = now;
        int x = key.chunk().x();
        int z = key.chunk().z();
        var members = new ArrayList<Arrival>();
        var positions = new ArrayList<Chunk>();
        members.add(first);
        positions.add(key.chunk());
        int left = x, right = x, top = z, bottom = z;
        for (int i = 0; i < positions.size(); i++) {
            Chunk center = positions.get(i);
            for (int side = 0; side < NEIGHBOR_X.length; side++) {
                int nx = center.x() + NEIGHBOR_X[side];
                int nz = center.z() + NEIGHBOR_Z[side];
                if (nx > left + WORLD_BATCH_SPAN - 1 || nx < right - WORLD_BATCH_SPAN + 1
                        || nz > top + WORLD_BATCH_SPAN - 1 || nz < bottom - WORLD_BATCH_SPAN + 1) continue;
                var location = new Chunk(nx, nz);
                Arrival adjacent = ARRIVALS.get(new Key(key.processor(), key.dimension(), key.layer(), location));
                if (adjacent == null || adjacent.worldDrawnAt != 0 || adjacent.worldReadyAt == 0
                        || adjacent.worldSeenAt != now || adjacent.unexplored != first.unexplored) continue;
                adjacent.worldDrawnAt = now;
                left = Math.min(left, nx);
                right = Math.max(right, nx);
                top = Math.min(top, nz);
                bottom = Math.max(bottom, nz);
                positions.add(location);
                members.add(adjacent);
            }
        }
        if (members.size() == 1) return null;

        int[] rows = new int[bottom - top + 1];
        for (Chunk position : positions) rows[position.z() - top] |= 1 << (position.x() - left);
        WorldBatch batch = new WorldBatch(left, top, right + 1, bottom + 1, rows, first.unexplored);
        for (Arrival member : members) member.worldBatch = batch;
        return batch;
    }

    private static final class WorldBatch {
        private record Corner(int x, int z, int dx, int dz) {}

        private final int left, top;
        private final int[] rows;
        private final float maxInset;
        private final float[] cuts;
        private final Corner[] corners;
        private final boolean unexplored;
        private long lastPaint;

        WorldBatch(int left, int top, int right, int bottom, int[] rows, boolean unexplored) {
            this.left = left << 4;
            this.top = top << 4;
            this.rows = rows;
            this.unexplored = unexplored;
            cuts = new float[rows.length * 2];
            maxInset = largestSquare(rows) * 8f;
            var turns = new ArrayList<Corner>();
            for (int z = 0; z <= bottom - top; z++) {
                for (int x = 0; x <= right - left; x++) {
                    int north = (z > 0 ? rows[z - 1] : 0) << 1 >>> x;
                    int south = (z < rows.length ? rows[z] : 0) << 1 >>> x;
                    boolean nw = (north & 1) != 0, ne = (north & 2) != 0;
                    boolean sw = (south & 1) != 0, se = (south & 2) != 0;
                    int occupied = Integer.bitCount((north & 3) | ((south & 3) << 2));
                    if (occupied == 1 || occupied == 3) {
                        turns.add(new Corner(x << 4, z << 4, ne != se ? 1 : -1, sw != se ? 1 : -1));
                    } else if (occupied == 2 && nw == se) {
                        // Two diagonally touching cells each have a turn at this vertex.
                        turns.add(new Corner(x << 4, z << 4, nw ? -1 : 1, -1));
                        turns.add(new Corner(x << 4, z << 4, se ? 1 : -1, 1));
                    }
                }
            }
            corners = turns.toArray(Corner[]::new);
        }

        void draw(VertexConsumer buffer, Matrix4f matrix, int originX, int originZ, long now, float time) {
            if (lastPaint == now) return;
            lastPaint = now;
            float x = left - originX, z = top - originZ;
            if (unexplored) {
                float inset = (maxInset + 3.2f) * smooth((time - 0.13f) / 0.67f);
                float energy = smooth(inset / 1.8f) * (1 - smooth((time - 0.65f) / 0.15f));
                drawInset(buffer, matrix, x, z, Math.max(0, inset - 3.2f), color(108 * energy, 0x13b7ad));
                drawInset(buffer, matrix, x, z, Math.max(0, inset - 0.9f), color(237 * energy, 0xaaffed));
                drawInset(buffer, matrix, x, z, inset, MASK);
            }
            int edge = color(232 * smooth(time / 0.14f) * (1 - smooth((time - 0.52f) / 0.36f)), 0x64ffe1);
            if (edge >>> 24 != 0) {
                for (Corner turn : corners) {
                    corner(buffer, matrix, x + turn.x(), z + turn.z(), turn.dx(), turn.dz(), edge);
                }
            }
        }

        private void drawInset(VertexConsumer buffer, Matrix4f matrix, float x, float z, float distance, int tint) {
            if (distance >= maxInset || tint >>> 24 == 0) return;
            float end = rows.length * 16 - distance;
            int count = 0;
            cuts[count++] = distance;
            for (int row = 1; row < rows.length; row++) {
                float upper = row * 16 - distance, lower = row * 16 + distance;
                if (upper > distance && upper < end) cuts[count++] = upper;
                if (lower > distance && lower < end) cuts[count++] = lower;
            }
            cuts[count++] = end;
            Arrays.sort(cuts, 0, count);
            float start = distance;
            int previous = 0;
            // A band keeps only columns present across the entire vertical inset window.
            for (int i = 0; i + 1 < count; i++) {
                if (cuts[i] == cuts[i + 1]) continue;
                float middle = (cuts[i] + cuts[i + 1]) * 0.5f;
                int first = (int) ((middle - distance) / 16);
                int last = Math.min(rows.length - 1, (int) ((middle + distance) / 16));
                int common = rows[first];
                for (int row = first + 1; row <= last && common != 0; row++) common &= rows[row];
                if (common != previous) {
                    drawBand(buffer, matrix, x, z + start, z + cuts[i], previous, distance, tint);
                    previous = common;
                    start = cuts[i];
                }
            }
            drawBand(buffer, matrix, x, z + start, z + end, previous, distance, tint);
        }

        private static void drawBand(VertexConsumer buffer, Matrix4f matrix, float x, float top, float bottom,
                                     int columns, float distance, int tint) {
            while (columns != 0) {
                int first = Integer.numberOfTrailingZeros(columns);
                int length = Integer.numberOfTrailingZeros(~(columns >>> first));
                rect(buffer, matrix, x + first * 16 + distance, top, x + (first + length) * 16 - distance, bottom, tint);
                columns ^= ((1 << length) - 1) << first;
            }
        }

        private static int largestSquare(int[] rows) {
            int largest = 1;
            for (int first = 0; first < rows.length; first++) {
                int common = rows[first];
                for (int last = first + 1; last < rows.length && common != 0; last++) {
                    common &= rows[last];
                    int size = last - first + 1;
                    int run = common;
                    for (int i = 1; i < size && run != 0; i++) run &= run >>> 1;
                    if (run != 0) largest = Math.max(largest, size);
                }
            }
            return largest;
        }
    }

    private static void corner(VertexConsumer buffer, Matrix4f matrix, float x, float z, int dx, int dz, int edge) {
        float left = x + (dx < 0 ? -4.5f : 0), top = z + (dz < 0 ? -4.5f : 0);
        rect(buffer, matrix, left, z - 0.42f, left + 4.5f, z + 0.42f, edge);
        rect(buffer, matrix, x - 0.42f, top, x + 0.42f, top + 4.5f, edge);
    }

    private static boolean finished(long now, Arrival arrival, long start) {
        return start == 0 ? now - arrival.queuedAt >= WAIT_LIMIT : now - start >= DURATION;
    }

    private static void drawReveal(VertexConsumer buffer, Matrix4f matrix, float left, float top, float time, boolean unexplored) {
        float bottom = top + 16;
        float fade = 1 - smooth((time - 0.68f) / 0.32f);
        float grid = fade * smooth(time / 0.10f);
        if (unexplored) {
            for (int col = 0; col < 4; col++) {
                float x = left + col * 4;
                float progress = smooth((time - 0.09f - col * 0.065f) / 0.61f);
                float line = top + progress * 16;
                if (progress < 1) {
                    rect(buffer, matrix, x, line, x + 4, bottom, MASK);
                    for (int row = 4; row < 16; row += 4) {
                        if (top + row >= line) {
                            rect(buffer, matrix, x, top + row, x + 4, top + row + 0.3f, color(138 * grid, 0x327487));
                        }
                    }
                    if (col > 0) {
                        rect(buffer, matrix, x, line, x + 0.3f, bottom, color(125 * grid, 0x327487));
                    }
                }
                float energy = fade * smooth(progress / 0.14f) * (1 - smooth((progress - 0.91f) / 0.09f));
                if (energy > 0) {
                    rect(buffer, matrix, x, Math.max(top, line - 2.4f), x + 4, line, color(130 * energy, 0x17a3ad));
                    rect(buffer, matrix, x, line - 0.25f, x + 4, line + 0.45f, color(245 * energy, 0xaafff2));
                }
            }
        }
        int edge = color(205 * fade * smooth(time / 0.10f), 0x54f3da);
        for (int side = 0; side < 2; side++) {
            float x = left + side * 12;
            float z = top + side * 15.4f;
            rect(buffer, matrix, left, z, left + 4, z + 0.6f, edge);
            rect(buffer, matrix, left + 12, z, left + 16, z + 0.6f, edge);
            float borderX = side == 0 ? x : x + 3.4f;
            rect(buffer, matrix, borderX, top, borderX + 0.6f, top + 4, edge);
            rect(buffer, matrix, borderX, bottom - 4, borderX + 0.6f, bottom, edge);
        }
    }

    private static float smooth(float value) {
        float t = Math.clamp(value, 0f, 1f);
        return t * t * (3 - 2 * t);
    }

    private static int color(float alpha, int rgb) {
        return (int) alpha << 24 | rgb;
    }

    private static void rect(VertexConsumer buffer, Matrix4f matrix, float x1, float z1, float x2, float z2, int color) {
        if (x1 >= x2 || z1 >= z2 || color >>> 24 == 0) return;
        buffer.addVertex(matrix, x1, z2, 0).setColor(color);
        buffer.addVertex(matrix, x2, z2, 0).setColor(color);
        buffer.addVertex(matrix, x2, z1, 0).setColor(color);
        buffer.addVertex(matrix, x1, z1, 0).setColor(color);
    }
}
