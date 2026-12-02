package dev.xaeromapsync;

import dev.xaeromapsync.mixin.PixelAccessor;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.biome.Biome;
import xaero.map.MapProcessor;
import xaero.map.region.MapBlock;
import xaero.map.region.MapTile;
import xaero.map.region.Overlay;

final class TileCodec {
    static final int MAX_BYTES = Relay.MAX_PAYLOAD_BYTES;
    private static final int MAX_PALETTE = 1024;
    private static final int MAX_OVERLAYS = 24;
    private static final Map<BlockState, String> STATE_NAMES = new HashMap<>();

    record Terrain(MapBlock[] blocks, int version, int caveStart, int caveDepth) {
        void writeTo(MapTile tile) {
            for (int i = 0; i < blocks.length; i++) tile.setBlock(i / 16, i % 16, blocks[i]);
            tile.setWorldInterpretationVersion(version);
            tile.setWrittenCave(caveStart, caveDepth);
        }

        long terrainKey() {
            long key = 0xcbf29ce484222325L;
            for (MapBlock block : blocks) key = terrainPixel(key, block);
            return key;
        }
    }

    static long terrainKey(MapTile tile) {
        long key = 0xcbf29ce484222325L;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) key = terrainPixel(key, tile.getBlock(x, z));
        }
        return key;
    }

    private static long terrainPixel(long key, MapBlock block) {
        if (block == null) return mix(key, 0);
        key = mix(key, System.identityHashCode(block.getState()));
        key = mix(key, block.getHeight());
        key = mix(key, block.getTopHeight());
        key = mix(key, java.util.Objects.hashCode(block.getBiome()));
        int overlays = block.getNumberOfOverlays();
        key = mix(key, overlays);
        if (overlays > 0) for (Overlay overlay : block.getOverlays()) {
            key = mix(key, System.identityHashCode(overlay.getState()));
            key = mix(key, overlay.getOpacity());
        }
        return key;
    }

    private static long mix(long key, int value) {
        return (key ^ Integer.toUnsignedLong(value)) * 0x100000001b3L;
    }

    static byte[] encode(MapTile tile) throws IOException {
        Map<String, Integer> palette = new LinkedHashMap<>();
        ByteArrayOutputStream pixels = new ByteArrayOutputStream(4096);
        try (DataOutputStream out = new DataOutputStream(pixels)) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    MapBlock block = tile.getBlock(x, z);
                    if (block == null || block.getState() == null) return null;
                    out.writeShort(paletteIndex(palette, stateName(block.getState())));
                    out.writeShort(block.getHeight());
                    out.writeShort(block.getTopHeight());
                    out.writeByte(light(block));
                    out.writeShort(block.getBiome() == null ? 0 : paletteIndex(palette, block.getBiome().identifier().toString()));
                    int count = block.getNumberOfOverlays();
                    if (count > MAX_OVERLAYS) return null;
                    out.writeByte(count);
                    if (count == 0) continue;
                    for (Overlay overlay : block.getOverlays()) {
                        out.writeShort(paletteIndex(palette, stateName(overlay.getState())));
                        out.writeByte(light(overlay));
                        out.writeByte(overlay.getOpacity());
                    }
                }
            }
        }
        if (palette.size() > MAX_PALETTE) return null;
        ByteArrayOutputStream payload = new ByteArrayOutputStream(4096);
        try (DataOutputStream out = new DataOutputStream(payload)) {
            out.writeShort(palette.size());
            for (String item : palette.keySet()) out.writeUTF(item);
            out.writeByte(tile.getWorldInterpretationVersion());
            out.writeInt(tile.getWrittenCaveStart());
            out.writeByte(tile.getWrittenCaveDepth());
            pixels.writeTo(out);
        }
        return payload.size() <= MAX_BYTES ? payload.toByteArray() : null;
    }

    static Terrain decode(byte[] payload, MapProcessor processor) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int count = in.readUnsignedShort();
            if (count == 0 || count > MAX_PALETTE) throw new IOException("Invalid tile palette");
            String[] palette = new String[count + 1];
            for (int i = 1; i <= count; i++) {
                palette[i] = in.readUTF();
                if (palette[i].length() > 512) throw new IOException("Palette entry is too long");
            }
            BlockState[] states = new BlockState[count + 1];
            int version = in.readUnsignedByte();
            int caveStart = in.readInt();
            int caveDepth = in.readUnsignedByte();
            MapBlock[] blocks = new MapBlock[256];
            for (int i = 0; i < blocks.length; i++) {
                BlockState state = state(in.readUnsignedShort(), palette, states, processor);
                int height = in.readShort();
                int top = in.readShort();
                int light = in.readUnsignedByte();
                int biomeIndex = in.readUnsignedShort();
                if (biomeIndex >= palette.length) throw new IOException("Invalid biome index");
                var biome = biomeIndex == 0 ? null : ResourceKey.<Biome>create(Registries.BIOME, Identifier.parse(palette[biomeIndex]));
                MapBlock block = new MapBlock();
                block.setState(state);
                block.setHeight(height);
                block.setTopHeight(top);
                block.setBiome(biome);
                block.setLight((byte) (light & 15));
                block.setGlowing((light & 16) != 0);
                block.setSlopeUnknown(true);
                int overlays = in.readUnsignedByte();
                if (overlays > MAX_OVERLAYS) throw new IOException("Too many overlays");
                for (int j = 0; j < overlays; j++) {
                    BlockState overlayState = state(in.readUnsignedShort(), palette, states, processor);
                    int overlayLight = in.readUnsignedByte();
                    int opacity = in.readUnsignedByte();
                    if (opacity > 15) throw new IOException("Invalid opacity");
                    Overlay overlay = new Overlay(overlayState, (byte) (overlayLight & 15), (overlayLight & 16) != 0);
                    overlay.increaseOpacity(opacity);
                    block.addOverlay(processor.getOverlayManager().getOriginal(overlay));
                }
                blocks[i] = block;
            }
            if (in.read() != -1) throw new IOException("Trailing tile data");
            return new Terrain(blocks, version, caveStart, caveDepth);
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid terrain identifier", ex);
        }
    }

    private static String stateName(BlockState state) {
        return STATE_NAMES.computeIfAbsent(state, BlockStateParser::serialize);
    }

    private static int paletteIndex(Map<String, Integer> palette, String key) {
        return palette.computeIfAbsent(key, unused -> palette.size() + 1);
    }

    private static int light(Object pixel) {
        PixelAccessor access = (PixelAccessor) pixel;
        return (access.syncLight() & 15) | (access.syncGlowing() ? 16 : 0);
    }

    private static BlockState state(int index, String[] palette, BlockState[] states, MapProcessor processor) throws IOException {
        if (index <= 0 || index >= states.length) throw new IOException("Invalid block index");
        if (states[index] == null) {
            try {
                states[index] = BlockStateParser.parseForBlock(processor.getWorldBlockLookup(), palette[index], false).blockState();
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ex) {
                throw new IOException("Unknown map block", ex);
            }
        }
        return states[index];
    }
}
