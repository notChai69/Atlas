package dev.xaeromapsync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;

final class VoxyCodec {
    static final int VOXELS = 4096;
    private static final int PALETTE_LIMIT = 1024;
    private static final int PROTOCOL = 1;
    private final Map<Integer, String> blocks = new HashMap<>();
    private final Map<String, Integer> decodedBlocks = new HashMap<>();
    private final Map<String, Integer> decodedBiomes = new HashMap<>();
    private Mapper.BiomeEntry[] biomes = new Mapper.BiomeEntry[0];

    record Material(String block, String biome) {}

    byte[] encode(long[] voxels, Mapper mapper) throws IOException {
        var palette = new LinkedHashMap<Long, Integer>();
        var indices = new short[VOXELS];
        for (int i = 0; i < VOXELS; i++) {
            long material = voxels[i] & 0x00ff_ffff_ffff_ffffL;
            Integer index = palette.get(material);
            if (index == null) {
                if (palette.size() == PALETTE_LIMIT) throw new IOException("Voxy palette is too large");
                index = palette.size();
                palette.put(material, index);
            }
            indices[i] = index.shortValue();
        }
        var buffer = new ByteArrayOutputStream(8192);
        try (var out = new DataOutputStream(buffer)) {
            out.writeByte(PROTOCOL);
            out.writeShort(palette.size());
            for (long material : palette.keySet()) {
                Material name = material(material, mapper);
                out.writeUTF(name.block());
                out.writeUTF(name.biome());
            }
            int bits = Math.max(1, Integer.SIZE - Integer.numberOfLeadingZeros(palette.size() - 1));
            int pack = 0;
            int used = 0;
            for (short index : indices) {
                pack |= index << used;
                used += bits;
                while (used >= 8) {
                    out.writeByte(pack);
                    pack >>>= 8;
                    used -= 8;
                }
            }
            for (long voxel : voxels) out.writeByte(Mapper.getLightId(voxel));
        }
        if (buffer.size() > Relay.MAX_PAYLOAD_BYTES) throw new IOException("Voxy section is too large");
        return buffer.toByteArray();
    }

    VoxelizedSection decode(byte[] payload, Mapper mapper, RegistryAccess registry) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
            if (in.readUnsignedByte() != PROTOCOL) throw new IOException("Unsupported Voxy data format");
            int size = in.readUnsignedShort();
            if (size == 0 || size > PALETTE_LIMIT) throw new IOException("Invalid Voxy palette length");
            var palette = new long[size];
            for (int i = 0; i < size; i++) {
                String blockName = in.readUTF();
                String biomeName = in.readUTF();
                if (blockName.length() > 512 || biomeName.length() > 255) throw new IOException("Invalid Voxy palette entry");
                if (blockName.isEmpty()) continue;
                int block = blockId(blockName, mapper, registry);
                int biome = biomeId(biomeName, mapper, registry);
                palette[i] = Mapper.composeMappingId((byte) 0, block, biome);
            }
            int bits = Math.max(1, Integer.SIZE - Integer.numberOfLeadingZeros(size - 1));
            int mask = (1 << bits) - 1;
            var section = VoxelizedSection.createEmpty();
            int pack = 0;
            int present = 0;
            for (int i = 0; i < VOXELS; i++) {
                while (present < bits) {
                    pack |= in.readUnsignedByte() << present;
                    present += 8;
                }
                int index = pack & mask;
                if (index >= size) throw new IOException("Invalid Voxy material index");
                section.section[i] = palette[index];
                section.lvl0NonAirCount += Mapper.isNotAirInt(palette[index]);
                pack >>>= bits;
                present -= bits;
            }
            for (int i = 0; i < VOXELS; i++) section.section[i] = Mapper.withLight(section.section[i], in.readUnsignedByte());
            if (in.read() != -1) throw new IOException("Trailing Voxy section data");
            return section;
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid Voxy material name", ex);
        }
    }

    private Material material(long voxel, Mapper mapper) throws IOException {
        int block = Mapper.getBlockId(voxel);
        if (block == 0) return new Material("", "");
        String name = blocks.computeIfAbsent(block, id -> BlockStateParser.serialize(mapper.getBlockStateFromBlockId(id)));
        int biome = Mapper.getBiomeId(voxel);
        if (biome >= biomes.length) biomes = mapper.getBiomeEntries();
        if (biome >= biomes.length) throw new IOException("Unknown Voxy biome id");
        return new Material(name, biomes[biome].biome);
    }

    private int blockId(String name, Mapper mapper, RegistryAccess registry) throws IOException {
        Integer known = decodedBlocks.get(name);
        if (known != null) return known;
        try {
            var state = BlockStateParser.parseForBlock(registry.lookupOrThrow(Registries.BLOCK), name, false).blockState();
            int id = mapper.getIdForBlockState(state);
            decodedBlocks.put(name, id);
            return id;
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ex) {
            throw new IOException("Unknown Voxy block " + name, ex);
        }
    }

    private int biomeId(String name, Mapper mapper, RegistryAccess registry) throws IOException {
        Integer known = decodedBiomes.get(name);
        if (known != null) return known;
        var key = ResourceKey.create(Registries.BIOME, Identifier.parse(name));
        var holder = registry.lookupOrThrow(Registries.BIOME).get(key)
                .orElseThrow(() -> new IOException("Unknown Voxy biome " + name));
        int id = mapper.getIdForBiome(holder);
        decodedBiomes.put(name, id);
        return id;
    }
}
