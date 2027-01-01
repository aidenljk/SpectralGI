package dev.spectralgi;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/** No game classes. Exercise the same shelf, byte layout and movie reader as live capture. */
public final class EntityAtlasTest {
    private static ByteBuffer bytes(int size) {
        return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
    }

    private static EntityAtlas.Patch texture(int w, int h, int color) {
        byte[] pixels = new byte[w * h * 4];
        ByteBuffer b = ByteBuffer.wrap(pixels).order(ByteOrder.nativeOrder());
        while (b.hasRemaining()) b.putInt(color);
        return new EntityAtlas.Patch(0, 0, w, h, pixels);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void shelves() {
        var shelf = new EntityAtlas(8, 4, 4);
        int[] first = shelf.place("a", texture(5, 3, -1));
        require(first == shelf.place("a", texture(5, 3, -1)), "Duplicate texture");
        require(shelf.place("too tall", texture(5, 2, -1)) == null, "Overflow");
        require(Arrays.equals(shelf.place("b", texture(3, 2, -2)), new int[]{5, 0, 3, 2}), "Last space lost");
        require(Arrays.equals(shelf.place("c", texture(8, 1, -3)), new int[]{0, 3, 8, 1}), "Shelf wrap");
        require(shelf.rows == 4 && shelf.patches.size() == 3, "Unexpected patch count");
        ByteBuffer src = bytes(8 * 4 * 4).putInt(0, 32).position(19);
        ByteBuffer atlas = EntityAtlas.plane(8, 4, 4, 17);
        atlas.put(0,src,0,8*4*4);
        require(atlas.position()==0 && atlas.remaining()==8*8*4, "Wrong plane size");
        require(EntityAtlas.blockRgbaBytes(16384,16384)==1<<30, "Maximum staging size");
        try {
            EntityAtlas.blockRgbaBytes(32768,16384);
            throw new AssertionError("Accepted an unrepresentable atlas");
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains("32768x16384"), "Missing dimensions");
        }
        require(EntityAtlas.availableRows(16384,16384)==0, "Maximum area");
        require(EntityAtlas.availableRows(8192,32767)==0, "Incomplete entity row group");
        require(EntityAtlas.availableRows(32768,8184)==8, "Wide block atlas");
        require(src.position() == 19 && atlas.getInt(0) == 32, "Block atlas changed");
        EntityAtlas.apply(atlas, 8, 4, shelf.patches);
        for (int y = 0; y < 4; ++y) for (int x = 0; x < 8; ++x) {
            int expected = y == 3 ? -3 : x < 5 ? -1 : y < 2 ? -2 : 17;
            require(atlas.getInt(4 * (8 * (y + 4) + x)) == expected, "Misplaced patch");
        }
    }

    private static void recycle() {
        var cache = new EntityAtlas.Cache(48);
        var small = texture(2, 2, 0);
        var large = texture(4, 2, -1);
        cache.put("a", small);
        cache.put("b", small);
        require(cache.get("a") == small, "Missing cached texture");
        cache.put("c", large);
        require(cache.get("a") == small && cache.get("b") == null, "LRU order");
        cache.put("c", small);
        cache.put("d", small);
        require(cache.get("a") == small, "Replacement counted twice");
        cache.clear();
        require(cache.get("a") == null, "Stale cache entry");
        var atlas = new EntityAtlas(4, 4, 2);
        atlas.place("a", small);
        atlas.place("b", small);
        require(atlas.place("c", small) == null && !atlas.needsRepack(), "Movie moved a UV");
        atlas.beginFrame();
        atlas.lookup("a");
        atlas.lookup("b");
        require(atlas.place("c", small) == null && !atlas.needsRepack(), "All textures are current");
        atlas.beginFrame();
        atlas.lookup("a");
        require(atlas.place("too tall", texture(1, 3, 1)) == null && !atlas.needsRepack(), "Impossible repack");
        require(atlas.place("c", small) == null && atlas.needsRepack(), "Stale texture still fills live atlas");
        require(atlas.lookup("b") != null && !atlas.needsRepack(), "Repack decided before frame end");
    }

    private static void movie() throws Exception {
        SceneSnapshot base = new SceneSnapshot();
        base.atlasW = 8;
        base.atlasH = 8;
        base.atlasUvRows = 4;
        Path dir = Files.createTempDirectory(Path.of("."), "entity-");
        Path record = dir.resolve("textures.bin.gz");
        try {
            for (int test = 0; test < 6; ++test) {
                try (var out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(record)))) {
                    out.writeFloat(.2f);
                    out.writeInt(1); out.writeInt(0); out.writeInt(3); out.writeInt(2);
                    out.write(texture(3, 2, 6).rgba());
                    out.writeFloat(test == 3 ? .1f : .4f);
                    out.writeInt(test == 1 ? 8 : 2);
                    out.writeInt(test == 2 ? 4 : 2);
                    out.writeInt(test == 4 ? Integer.MAX_VALUE : 3);
                    out.writeInt(2);
                    if (test != 5) out.write(texture(3, 2, 8).rgba());
                }
                try {
                    var result = Cinema.readTextures(dir, base);
                    require(test == 0 || test == 5, "Accepted invalid recording " + test);
                    require(result.size() == (test == 5 ? 1 : 2), "Wrong number of complete textures");
                    require(result.getFirst().time() == .2f && result.getFirst().patch().x() == 1, "Texture time or origin");
                } catch (IOException e) {
                    if (test == 0 || test == 5) throw e;
                }
            }
        } finally {
            Files.deleteIfExists(record);
            Files.deleteIfExists(dir);
        }
    }

    private static ByteBuffer render() {
        int w = 48, h = 32;
        float[] c = new float[32];
        c[1] = 2; c[4] = -1; c[6] = 1; c[11] = -1; c[12] = .7f; c[13] = (float)w / h;
        c[15] = 1; c[17] = 1; c[18] = -1; c[23] = 100;
        float[] settings = {0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17};
        NativeBridge.offlineBegin(w, h, settings, c, null, true);
        NativeBridge.offlineRender(4, 0, 0, w, h);
        ByteBuffer result = bytes(w * h * 16);
        NativeBridge.offlineRead(result, null, null, null, null);
        require(result.getFloat(12) == 4, "Film weight");
        return result;
    }

    private static void gpu() {
        NativeBridge.loadOffline();
        try {
            NativeBridge.offlineReset();
            ByteBuffer atlas = EntityAtlas.plane(8, 4, 4, 0xff404040);
            NativeBridge.offlineAtlas(8, 8, atlas);
            NativeBridge.offlineAtlasRows(4);
            ByteBuffer floor = bytes(100);
            for (int i = 0; i < 4; ++i) {
                floor.putFloat(i < 2 ? -8 : 8).putFloat(0).putFloat(i == 0 || i == 3 ? -8 : 8);
                floor.putFloat(.5f).putFloat(1.375f).putInt(-1);
            }
            NativeBridge.offlineSection(0, SceneSnapshot.ENTITY_KEY_Y, 0, floor.putInt(4).flip(), 1);
            var before = render();
            var patch = new EntityAtlas.Patch(2, 1, 4, 2, texture(4, 2, 0xff1088dd).rgba());
            var uploads = new EntityAtlas.Upload();
            try {
                uploads.send(patch, 0, true);
                throw new AssertionError("Overwrote the block atlas");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("reserved rows"), "Unexpected atlas rejection");
            }
            uploads.send(patch, 4, true);
            var modified = render();
            require(!before.equals(modified), "Patch did not reach entity geometry");
            EntityAtlas.apply(atlas, 8, 4, List.of(patch));
            NativeBridge.offlineAtlas(8, 8, atlas);
            NativeBridge.offlineAtlasRows(4);
            require(render().equals(modified), "Rectangle and whole uploads differ");
        } finally { NativeBridge.offlineClose(); }
    }

    public static void main(String[] args) throws Exception {
        shelves();
        recycle();
        movie();
        if (Boolean.getBoolean("gpu")) gpu();
        System.out.println("PASS entity texture layout and cinema patches");
    }
}
