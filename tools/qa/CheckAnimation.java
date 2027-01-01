package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashSet;

/** Verify diamond_block from copperleaf.py --metadata in two or more live captures.
 * The game clock owns animation. Check the active frame in the base atlas and
 * an actual UV reference, without assuming a stitch order or frame number. */
public final class CheckAnimation {
    private static final int SIDE = Integer.getInteger("framePixels", 256);

    private static int frame(int rgba) {
        int r = rgba & 255;
        if (r < 13 || (r - 13) % 14 != 0) return -1;
        int i = (r - 13) / 14;
        int value = 0xff000000 | ((223 - 11 * i) << 16) | ((47 + 6 * i) << 8) | r;
        return i < 16 && rgba == value ? i : -1;
    }

    private static boolean uniform(SceneSnapshot s, int left, int top, int rgba) {
        if (left + SIDE > s.atlasW || top + SIDE > s.atlasUvRows) return false;
        for (int y = top; y < top + SIDE; y++)
            for (int x = left; x < left + SIDE; x++)
                if (s.atlas.getInt(4 * (y * s.atlasW + x)) != rgba) return false;
        return true;
    }

    private static boolean referenced(SceneSnapshot s, int left, int top) {
        for (var section : s.sections) {
            ByteBuffer b = section.quads();
            for (int p = b.position(); p < b.limit(); p += TerrainCodec.QUAD_BYTES) {
                float u = 0, v = 0;
                for (int k = p; k < p + 96; k += 24) {
                    u += b.getFloat(k + 12);
                    v += b.getFloat(k + 16);
                }
                float x = .25f * s.atlasW * u - left, y = .25f * s.atlasUvRows * v - top;
                if (x >= 0 && x < SIDE && y >= 0 && y < SIDE) return true;
            }
        }
        return false;
    }

    private static int check(Path path) throws Exception {
        var s = SceneSnapshot.load(path);
        for (int y = 0; y <= s.atlasUvRows - SIDE; y++)
            for (int x = 0; x <= s.atlasW - SIDE; x++) {
                int rgba = s.atlas.getInt(4 * (y * s.atlasW + x));
                int i = frame(rgba);
                if (i >= 0 && uniform(s, x, y, rgba) && referenced(s, x, y)) {
                    System.out.println(path.getFileName() + " at " + x + "," + y + " frame " + i);
                    return i;
                }
            }
        throw new AssertionError("Missing or partial animated block in " + path);
    }

    public static void main(String[] args) throws Exception {
        if (SIDE<128 || SIDE>1024 || Integer.bitCount(SIDE)!=1)
            throw new IllegalArgumentException("framePixels must be 128, 256, 512 or 1024");
        var frames = new HashSet<Integer>();
        for (String file : args) frames.add(check(Path.of(file)));
        if (frames.size() < 2) throw new AssertionError("Need two different active frames");
        System.out.println("PASS " + frames.size() + " distinct frames with all " + (SIDE * SIDE) + " pixels and UVs");
    }
}
