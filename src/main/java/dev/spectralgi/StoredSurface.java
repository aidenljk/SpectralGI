package dev.spectralgi;

import java.util.Arrays;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;

/** Extract soil, cliff samples and separated roofs from the already generated part of a 1.21
 * Overworld chunk. The I/O thread never touches a live world or a registry. */
final class StoredSurface {
    private static final int WATER_DEPTH = 24;
    final int x, z;
    final String[] blocks = new String[256], biomes = new String[256], floors = new String[256];
    final byte[] depth = new byte[256];
    final short[] height = new short[256];
    final String[] interior = new String[256];
    record Roof(int base, int height, String block) {}
    Roof[] roofs;

    private StoredSurface(int x, int z) {
        this.x = x;
        this.z = z;
        Arrays.fill(height, (short)HorizonTile.EMPTY);
    }

    /** Since 1.16 values do not straddle two words. Empty and malformed
     * palettes are missing data, never a fallback to the first entry. */
    private record Palette(String[] names, long[] data, int bits) {
        static Palette read(NbtCompound section, boolean block) {
            var entries = section.getList("palette", block ? NbtElement.COMPOUND_TYPE : NbtElement.STRING_TYPE);
            int size = entries.size();
            if (size < 1 || size > (block ? 4096 : 64)) return null;
            String[] names = new String[size];
            for (int i = 0; i < size; i++) {
                names[i] = block ? entries.getCompound(i).getString("Name") : entries.getString(i);
                if (names[i].isEmpty() || names[i].length() > 512) return null;
            }
            int bits = Math.max(block ? 4 : 1, 32 - Integer.numberOfLeadingZeros(size - 1));
            return new Palette(names, section.getLongArray("data"), bits);
        }
        String get(int index) {
            int i = names.length == 1 ? 0 : unpack(data, bits, index);
            return i >= 0 && i < names.length ? names[i] : null;
        }
    }

    private static int unpack(long[] values, int bits, int index) {
        int per = 64 / bits;
        if (index / per >= values.length) return -1;
        return (int)(values[index / per] >>> (index % per * bits)) & ((1 << bits) - 1);
    }

    private static String block(Palette[] palettes, int h, int i) {
        var section = palettes[h >> 4];
        return section == null ? null : section.get((h & 15) * 256 + i);
    }

    private static boolean air(String name) {
        return "minecraft:air".equals(name) || "minecraft:cave_air".equals(name)
                || "minecraft:void_air".equals(name);
    }

    /** A missing or corrupt palette is unknown, never evidence of open space. */
    private int lower(Palette[] blocks, int i, int h, int bottom, String top) {
        int base = HorizonTile.underside(h, 0, y -> air(block(blocks, y, i)));
        if (base == h) return h;
        for (int y = base - 3; y >= 0; --y) {
            String name = block(blocks, y, i);
            if (name == null) return h;
            if (!air(name)) {
                if (roofs == null) roofs = new Roof[256];
                roofs[i] = new Roof(base + bottom, h + bottom, top);
                return y + 1;
            }
        }
        return h;
    }

    private static boolean water(String name) {
        return switch (name) {
            case "minecraft:water", "minecraft:bubble_column", "minecraft:kelp", "minecraft:kelp_plant",
                    "minecraft:seagrass", "minecraft:tall_seagrass" -> true;
            default -> false;
        };
    }

    // OCEAN_FLOOR can name the deck itself. Probe only the already
    // decoded water column beneath a confirmed roof. A missing palette
    // or an air gap is not evidence of a solid bottom.
    private static int submergedFloor(Palette[] blocks, int i, int h) {
        int stop = Math.max(0,h-1-WATER_DEPTH);
        for (int y = h-2; y >= stop; --y) {
            String name = block(blocks,y,i);
            if (name == null || air(name)) return 0;
            if (!water(name)) return y+1;
        }
        return 0;
    }

    static StoredSurface decode(NbtCompound root, int x, int z, int bottom, int height) {
        if (!root.contains("xPos", NbtElement.INT_TYPE) || !root.contains("zPos", NbtElement.INT_TYPE)
                || root.getInt("xPos") != x || root.getInt("zPos") != z
                || height < 16 || height > 4096 || (height & 15) != 0 || (bottom & 15) != 0) return null;
        switch (root.getString("Status")) {
            case "minecraft:full", "minecraft:spawn", "minecraft:light",
                    "minecraft:initialize_light", "minecraft:features" -> {}
            default -> { return null; } // no terrain generation for incomplete neighbours
        }
        var maps = root.getCompound("Heightmaps");
        long[] surface = maps.getLongArray("MOTION_BLOCKING");
        if (surface.length == 0) surface = maps.getLongArray("WORLD_SURFACE");
        int bits = 32 - Integer.numberOfLeadingZeros(height);
        int words = 1 + 255 / (64 / bits);
        if (surface.length != words) return null;
        long[] floor = maps.getLongArray("OCEAN_FLOOR");
        Palette[] blocks = new Palette[height >> 4], biomes = new Palette[height >> 4];
        var sections = root.getList("sections", NbtElement.COMPOUND_TYPE);
        if (sections.size() > blocks.length + 2) return null;
        for (int i = 0; i < sections.size(); ++i) {
            var section = sections.getCompound(i);
            int k = section.getByte("Y") - (bottom >> 4);
            if (k < 0 || k >= blocks.length) continue;
            blocks[k] = Palette.read(section.getCompound("block_states"), true);
            biomes[k] = Palette.read(section.getCompound("biomes"), false);
        }
        StoredSurface result = new StoredSurface(x, z);
        int valid = 0;
        for (int i = 0; i < 256; ++i) {
            int h = unpack(surface, bits, i);
            if (h <= 0 || h > height) continue;
            String top = block(blocks,h-1,i);
            if (top == null || air(top)) continue;
            if (!top.endsWith("_leaves") && !top.equals("minecraft:water") && !top.equals("minecraft:lava")) {
                int ground = result.lower(blocks, i, h, bottom, top);
                if (ground != h) {
                    h = ground;
                    top = block(blocks, h - 1, i);
                }
            }
            result.height[i] = (short)(h + bottom);
            result.blocks[i] = top;
            if (h >= 6 && !top.endsWith("_leaves") && !top.equals("minecraft:water")) {
                String inside = block(blocks,h-6,i);
                if (inside != null && !air(inside) && !top.equals(inside)) result.interior[i] = inside;
            }
            ++valid;
            Palette palette = biomes[(h-1)>>4];
            if (palette != null) result.biomes[i] = palette.get(((h-1)&12)*4 + (i>>4&12) + (i>>2&3));
            int sea = floor.length == words ? unpack(floor,bits,i) : 0;
            if (sea > h && sea <= height && result.roofs != null && result.roofs[i] != null
                    && water(top)) sea = submergedFloor(blocks,i,h);
            if (sea > 0 && sea < h && h - sea <= WATER_DEPTH) {
                result.depth[i] = (byte)(h - sea);
                result.floors[i] = block(blocks,sea-1,i);
            }
        }
        return valid == 0 ? null : result;
    }
}
