package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.HashSet;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.world.World;

/** Single render-thread owner of the outer landscape. Only the optional
 * storage decoder runs off-thread. Server observations always take priority. */
final class DistantTerrain implements DistantGrid.Retire {
    static boolean stored = Settings.flag("storedTerrain",false);
    static int radius = Settings.integer("distantChunks",64,0,96);
    private static final int KEY = SceneSnapshot.LANDSCAPE_KEY_Y;
    private final DistantGrid grid;
    private TerrainArchive archive;
    private int loadingRadius;

    DistantTerrain(DistantGrid.Near near) {
        grid = new DistantGrid(near, NativeBridge::landscape, true);
    }

    static boolean available() {
        var client = MinecraftClient.getInstance();
        return client != null && client.getServer() != null && client.world != null
                && client.world.getRegistryKey() == World.OVERWORLD;
    }

    private void source(ClientWorld world) {
        int requested = stored && radius > 0 && available() ? radius : 0;
        if (requested == loadingRadius) return;
        stopReader();
        if (requested == 0) grid.discardArchive();
        else {
            var server = MinecraftClient.getInstance().getServer();
            var region = server.getSavePath(WorldSavePath.ROOT).resolve("region");
            if (Files.isDirectory(region, LinkOption.NOFOLLOW_LINKS))
                archive = new TerrainArchive(region,world.getBottomY(),world.getHeight(),requested);
        }
        loadingRadius = requested;
    }

    private void stopReader() {
        if (archive != null) archive.close();
        archive = null;
        loadingRadius = 0;
    }

    void clear(boolean evict) {
        stopReader();
        grid.clear(evict);
    }

    void remember(HorizonTile t) {
        grid.put(new DistantTile(t.x,t.z,false,t),this);
    }

    @Override public void discarded(int x, int z) {
        if (archive != null) archive.discarded(x,z);
    }

    void invalidate(int x, int z) { grid.invalidate(x,z); }

    boolean sync(ClientWorld world, HorizonPalette palette, int x, int z) {
        source(world);
        if (archive != null && !SpectralClient.reference) {
            archive.center(x,z);
            // Bounded batches. Never block the render thread on I/O or inflate.
            long start = System.nanoTime();
            for (int i = 0; i < 3; i++) {
                StoredSurface[] batch = archive.poll();
                if (batch == null) break;
                // Only whole groups can be acknowledged by the reader.
                // Dropping one tile at the edge would leave a persistent
                // hole when the camera came back.
                var first = batch[0];
                if (Math.abs(first.x-x) > radius+12 || Math.abs(first.z-z) > radius+12)
                    discarded(first.x,first.z);
                else for (var t : batch)
                    if (grid.tile(t.x,t.z) == null) grid.put(palette.stored(world,t),this);
                if (System.nanoTime() - start >= 1_000_000L) break;
            }
        }
        return grid.sync(x,z,radius,8);
    }

    boolean resident(int x, int z) { return grid.resident(x,z); }
    int count() { return grid.count(); }
    int faces() { return grid.faces(); }
    boolean pending() {
        return grid.pending() > 0 || (!SpectralClient.reference && archive != null && archive.pending());
    }
    void log() {
        SpectralClient.LOG.info("Landscape: {} tiles, {} groups, {} quads, {} pending, archive {}",
                grid.tiles(),grid.count(),grid.faces(),grid.pending(), archive == null ? "off"
                : (archive.pending() ? "loading" : "idle") + ", errors " + archive.errors());
    }

    private static long key(int x, int z) { return (long)x << 32 | (z & 0xffffffffL); }

    void capture(List<SceneSnapshot.Section> out, HorizonTile.Neighbours detail) {
        var covered = new HashSet<Long>();
        var exact = new HashSet<Long>();
        for (var s : out) if (s.count() != 0 && s.y() < SceneSnapshot.ENTITY_KEY_Y/2) {
            long key = key(s.x(),s.z());
            covered.add(key);
            if (s.y() != SceneSnapshot.HORIZON_KEY_Y) exact.add(key);
        }
        grid.capture(new DistantGrid.Near() {
            public boolean covered(int x, int z) { return covered.contains(key(x,z)); }
            public HorizonTile fine(int x, int z) { return covered(x,z) ? detail.get(x,z) : null; }
            public HorizonTile clippedBy(int x, int z, int nx, int nz) {
                return exact.contains(key(x,z)) ? null : detail.get(nx,nz);
            }
        },(x,z,mesh,n) -> {
            var copy = ByteBuffer.allocateDirect(n*TerrainCodec.QUAD_BYTES).order(ByteOrder.nativeOrder());
            out.add(new SceneSnapshot.Section(x,KEY,z,n,copy.put(mesh).flip()));
        });
    }
}
