import java.nio.file.*;
import java.util.*;

/**
 * A block world built in code (no game): block states as in commands ("oak_stairs[facing=east,half=top]"; the
 * "minecraft:" prefix is optional), absolute coordinates. Also reads simple command files (fill / setblock lines,
 * e.g. a datapack's build function) so builds made for the game can be baked headlessly.
 */
final class Voxel {
    final Map<Long, String> blocks = new HashMap<>();

    // x: 21 bits (bits 43..63), y: 21 bits (22..42), z: 22 bits (0..21); |x|, |y| < 2^20, |z| < 2^21
    static long key(int x, int y, int z) { return ((long)(x + (1 << 20)) << 43) | ((long)(y + (1 << 20)) << 22) | (z + (1 << 21)); }
    static int kx(long k) { return (int)(k >>> 43) - (1 << 20); }
    static int ky(long k) { return (int)((k >>> 22) & ((1 << 21) - 1)) - (1 << 20); }
    static int kz(long k) { return (int)(k & ((1 << 22) - 1)) - (1 << 21); }

    static String norm(String state) {
        String s = state.trim();
        if (s.startsWith("minecraft:")) s = s.substring(10);
        return s.intern();
    }

    String get(int x, int y, int z) { return blocks.get(key(x, y, z)); }
    /** block name without properties, or null for air */
    String name(int x, int y, int z) { String s = get(x, y, z); return s == null ? null : base(s); }
    static String base(String state) { int b = state.indexOf('['); return b < 0 ? state : state.substring(0, b); }

    Voxel set(int x, int y, int z, String state) {
        String s = norm(state);
        if (s.equals("air") || s.equals("cave_air") || s.equals("void_air")) blocks.remove(key(x, y, z));
        else blocks.put(key(x, y, z), s);
        return this;
    }

    Voxel fill(int x1, int y1, int z1, int x2, int y2, int z2, String state) {
        for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); ++x)
            for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); ++y)
                for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); ++z) set(x, y, z, state);
        return this;
    }

    /** shell of the box filled, interior air (as /fill ... hollow) */
    Voxel hollow(int x1, int y1, int z1, int x2, int y2, int z2, String state) {
        int ax = Math.min(x1, x2), bx = Math.max(x1, x2), ay = Math.min(y1, y2), by = Math.max(y1, y2), az = Math.min(z1, z2), bz = Math.max(z1, z2);
        fill(ax, ay, az, bx, by, bz, state);
        if (bx - ax > 1 && by - ay > 1 && bz - az > 1) fill(ax + 1, ay + 1, az + 1, bx - 1, by - 1, bz - 1, "air");
        return this;
    }

    /** filled ellipsoid with radii rx, ry, rz around (cx, cy, cz) (block centres) */
    Voxel ellipsoid(double cx, double cy, double cz, double rx, double ry, double rz, String state) {
        for (int x = (int)Math.floor(cx - rx); x <= Math.ceil(cx + rx); ++x)
            for (int y = (int)Math.floor(cy - ry); y <= Math.ceil(cy + ry); ++y)
                for (int z = (int)Math.floor(cz - rz); z <= Math.ceil(cz + rz); ++z) {
                    double dx = (x + .5 - cx) / rx, dy = (y + .5 - cy) / ry, dz = (z + .5 - cz) / rz;
                    if (dx * dx + dy * dy + dz * dz <= 1) set(x, y, z, state);
                }
        return this;
    }

    /** vertical cylinder (radius r around the column centre cx, cz), from y1 to y2 */
    Voxel cylinder(double cx, double cz, double r, int y1, int y2, String state) {
        for (int x = (int)Math.floor(cx - r); x <= Math.ceil(cx + r); ++x)
            for (int z = (int)Math.floor(cz - r); z <= Math.ceil(cz + r); ++z) {
                double dx = x + .5 - cx, dz = z + .5 - cz;
                if (dx * dx + dz * dz <= r * r) fill(x, y1, z, x, y2, z, state);
            }
        return this;
    }

    /** Commands file: fill / setblock with absolute coordinates; other lines (execute, schedule, comments) ignored. */
    Voxel commands(Path file) throws Exception {
        for (String raw : Files.readAllLines(file)) {
            String line = raw.trim();
            if (line.startsWith("/")) line = line.substring(1);
            String[] f = splitArgs(line);
            try {
                if (f.length >= 8 && f[0].equals("fill")) {
                    int[] c = new int[6];
                    for (int i = 0; i < 6; ++i) c[i] = Integer.parseInt(f[1 + i]);
                    String mode = f.length > 8 ? f[8] : "replace";
                    if (mode.equals("hollow")) hollow(c[0], c[1], c[2], c[3], c[4], c[5], f[7]);
                    else if (mode.equals("replace") || mode.equals("destroy")) fill(c[0], c[1], c[2], c[3], c[4], c[5], f[7]);
                    else if (mode.equals("keep")) {
                        for (int x = Math.min(c[0], c[3]); x <= Math.max(c[0], c[3]); ++x)
                            for (int y = Math.min(c[1], c[4]); y <= Math.max(c[1], c[4]); ++y)
                                for (int z = Math.min(c[2], c[5]); z <= Math.max(c[2], c[5]); ++z) if (get(x, y, z) == null) set(x, y, z, f[7]);
                    }
                } else if (f.length >= 5 && f[0].equals("setblock")) {
                    set(Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), f[4]);
                }
            } catch (NumberFormatException e) { /* relative coordinates: not supported, skipped */ }
        }
        return this;
    }

    /** whitespace split that keeps [..] and {..} groups together */
    static String[] splitArgs(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder b = new StringBuilder();
        int depth = 0;
        for (char c : line.toCharArray()) {
            if (c == '[' || c == '{') ++depth;
            if (c == ']' || c == '}') --depth;
            if (Character.isWhitespace(c) && depth == 0) { if (b.length() > 0) { out.add(b.toString()); b.setLength(0); } }
            else b.append(c);
        }
        if (b.length() > 0) out.add(b.toString());
        return out.toArray(new String[0]);
    }

    int[] bounds() {
        int[] b = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        for (long k : blocks.keySet()) {
            b[0] = Math.min(b[0], kx(k)); b[1] = Math.min(b[1], ky(k)); b[2] = Math.min(b[2], kz(k));
            b[3] = Math.max(b[3], kx(k)); b[4] = Math.max(b[4], ky(k)); b[5] = Math.max(b[5], kz(k));
        }
        return b;
    }
}
