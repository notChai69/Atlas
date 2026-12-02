package dev.xaeromapsync;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;

/**
 * A read-only chunk rebuilt from an Atlas (Xaero) tile so JourneyMap can render it with its own colours.
 * Each column holds the top block, the transparent layers above it (water, ice, glass) and the biome.
 */
final class JourneyChunk extends LevelChunk {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final Map<String, BlockState> STATES = new ConcurrentHashMap<>();
    private static final Map<String, Holder<Biome>> BIOMES = new ConcurrentHashMap<>();
    private static final int MAX_PALETTE = 1024;
    private static final int MAX_OVERLAYS = 24;

    private final BlockState[] top = new BlockState[256];
    private final BlockState[][] overlays = new BlockState[256][];
    private final int[] height = new int[256];
    private final int[] topHeight = new int[256];
    @SuppressWarnings("unchecked")
    private final Holder<Biome>[] biomes = new Holder[256];
    final DataLayer light = new DataLayer();

    private JourneyChunk(Level level, ChunkPos pos) {
        super(level, pos);
    }

    static void clearCaches() {
        STATES.clear();
        BIOMES.clear();
    }

    /** Same wire format as {@code TileCodec}; independent from Xaero classes so it loads without Xaero. */
    static JourneyChunk decode(Level level, int chunkX, int chunkZ, byte[] payload) throws IOException {
        var blocks = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        var biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        Holder<Biome> plains = biomeRegistry.getOrThrow(Biomes.PLAINS);
        var chunk = new JourneyChunk(level, new ChunkPos(chunkX, chunkZ));
        int bottom = level.getMinY();
        try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int count = in.readUnsignedShort();
            if (count == 0 || count > MAX_PALETTE) throw new IOException("Invalid tile palette");
            String[] palette = new String[count + 1];
            for (int i = 1; i <= count; i++) {
                palette[i] = in.readUTF();
                if (palette[i].length() > 512) throw new IOException("Palette entry is too long");
            }
            BlockState[] states = new BlockState[count + 1];
            in.readUnsignedByte();
            in.readInt();
            in.readUnsignedByte();
            for (int i = 0; i < 256; i++) {
                BlockState state = state(in.readUnsignedShort(), palette, states, blocks);
                int h = in.readShort();
                int topH = in.readShort();
                int light = in.readUnsignedByte() & 15;
                int biomeIndex = in.readUnsignedShort();
                if (biomeIndex >= palette.length) throw new IOException("Invalid biome index");
                Holder<Biome> biome = biomeIndex == 0 ? plains : BIOMES.computeIfAbsent(palette[biomeIndex], id ->
                        biomeRegistry.get(ResourceKey.create(Registries.BIOME, Identifier.parse(id)))
                                .<Holder<Biome>>map(found -> found).orElse(plains));
                int overlayCount = in.readUnsignedByte();
                if (overlayCount > MAX_OVERLAYS) throw new IOException("Too many overlays");
                BlockState[] layers = overlayCount == 0 ? null : new BlockState[overlayCount];
                for (int j = 0; j < overlayCount; j++) {
                    layers[j] = state(in.readUnsignedShort(), palette, states, blocks);
                    in.readUnsignedByte();
                    if (in.readUnsignedByte() > 15) throw new IOException("Invalid opacity");
                }
                chunk.top[i] = state;
                chunk.height[i] = state.isAir() ? bottom - 1 : h;
                chunk.topHeight[i] = Math.max(chunk.height[i], layers == null ? chunk.height[i] : topH);
                chunk.overlays[i] = layers;
                chunk.biomes[i] = biome;
                // JourneyMap treats a light value above zero as open sky; keep block light for the night map.
                int x = i >> 4, z = i & 15;
                for (int y = 0; y < 16; y++) chunk.light.set(x, y, z, Math.max(1, light));
            }
            if (in.read() != -1) throw new IOException("Trailing tile data");
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid terrain identifier", ex);
        }
        return chunk;
    }

    private static BlockState state(int index, String[] palette, BlockState[] states,
                                    net.minecraft.core.HolderLookup<net.minecraft.world.level.block.Block> blocks) throws IOException {
        if (index <= 0 || index >= states.length) throw new IOException("Invalid block index");
        if (states[index] == null) {
            String name = palette[index];
            BlockState known = STATES.get(name);
            if (known == null) {
                try {
                    known = BlockStateParser.parseForBlock(blocks, name, false).blockState();
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ex) {
                    // A block from a mod the player does not have: draw nothing rather than fail the chunk.
                    known = AIR;
                }
                STATES.put(name, known);
            }
            states[index] = known;
        }
        return states[index];
    }

    private static int index(int x, int z) {
        return (x & 15) << 4 | (z & 15);
    }

    BlockState column(int x, int y, int z) {
        int i = index(x, z);
        int h = height[i];
        if (y == h) return top[i];
        if (y > h && y <= topHeight[i]) {
            BlockState[] layers = overlays[i];
            if (layers == null) return AIR;
            // Topmost layer first, the last one fills the rest down to the block below.
            int depth = topHeight[i] - y;
            return layers[Math.min(depth, layers.length - 1)];
        }
        return AIR;
    }

    @Override public BlockState getBlockState(BlockPos pos) {
        return column(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override public FluidState getFluidState(int x, int y, int z) {
        return column(x, y, z).getFluidState();
    }

    @Override public int getHeight(Heightmap.Types type, int x, int z) {
        return topHeight[index(x, z)] + 1;
    }

    @Override public Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ) {
        return biomes[index((quartX << 2) + 2, (quartZ << 2) + 2)];
    }
}
