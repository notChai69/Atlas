import re
import struct


IDENTIFIER = r"[a-z0-9_.-]+:[a-z0-9_./-]+"
BIOME = re.compile(IDENTIFIER)
BLOCK = re.compile(IDENTIFIER + r"(?:\[[a-z0-9_]+=[a-z0-9_.-]+(?:,[a-z0-9_]+=[a-z0-9_.-]+)*\])?")


class TileReader:
    def __init__(self, data):
        self.data = memoryview(data)
        self.offset = 0

    def read(self, size):
        end = self.offset + size
        if end > len(self.data):
            raise ValueError("truncated map tile")
        value = self.data[self.offset:end]
        self.offset = end
        return value

    def unpack(self, format):
        return struct.unpack(format, self.read(struct.calcsize(format)))

    def name(self, limit):
        size, = self.unpack(">H")
        if size > limit:
            raise ValueError("map palette entry is too long")
        return self.read(size).tobytes().decode("ascii")

    def finish(self):
        if self.offset != len(self.data):
            raise ValueError("trailing map tile bytes")


def validate_xaero(data):
    reader = TileReader(data)
    count, = reader.unpack(">H")
    if not 1 <= count <= 1024:
        raise ValueError("invalid Xaero palette size")
    names = [reader.name(512) for _ in range(count)]
    blocks = [False] + [BLOCK.fullmatch(name) is not None for name in names]
    biomes = [True] + [BIOME.fullmatch(name) is not None for name in names]
    reader.read(6)
    for _ in range(256):
        block, _, _, light, biome, overlays = reader.unpack(">HhhBHB")
        if block > count or not blocks[block] or biome > count or not biomes[biome] or light > 31 or overlays > 24:
            raise ValueError("invalid Xaero pixel")
        for _ in range(overlays):
            block, light, opacity = reader.unpack(">HBB")
            if block > count or not blocks[block] or light > 31 or opacity > 15:
                raise ValueError("invalid Xaero overlay")
    reader.finish()


def validate_voxy(data):
    reader = TileReader(data)
    protocol, count = reader.unpack(">BH")
    if protocol != 1 or not 1 <= count <= 1024:
        raise ValueError("invalid Voxy palette")
    for _ in range(count):
        block, biome = reader.name(512), reader.name(255)
        if (block or biome) and (not BLOCK.fullmatch(block) or not BIOME.fullmatch(biome)):
            raise ValueError("invalid Voxy material")
    bits = max(1, (count - 1).bit_length())
    packed = reader.read(512 * bits)
    if count != 1 << bits:
        mask, value, available = (1 << bits) - 1, 0, 0
        for byte in packed:
            value |= byte << available
            available += 8
            while available >= bits:
                if value & mask >= count:
                    raise ValueError("invalid Voxy material index")
                value >>= bits
                available -= bits
    reader.read(4096)
    reader.finish()
