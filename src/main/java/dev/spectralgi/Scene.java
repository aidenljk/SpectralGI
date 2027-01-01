package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import net.minecraft.client.render.chunk.ChunkBuilder;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import org.lwjgl.system.MemoryUtil;

/** Worker threads publish only accepted terrain builds. All GPU ownership stays on the render thread. */
public final class Scene {
    // Distance tiers. NEAR (config radius, default 5 sections) is the strict tier: full path tracing. The traced region
    // itself follows the game's render distance (config traceRadius: 0 = auto, at most AUTO_MAX; n = fixed), so
    // everything vanilla draws is traced; between NEAR and it the camera paths use the far tier (Params.tierBounces).
    static final int NEAR = Settings.integer("radius", 5, 1, 16);
    static final int AUTO_MAX = Settings.integer("traceRadiusMax", 12, 2, 16);
    static volatile int traceSetting = Settings.integer("traceRadius", 0, 0, 16);
    private static int RADIUS = NEAR, Y_RADIUS = Math.min(NEAR + 1, 8), renderDistance = NEAR;
    private static final int UPLOADS = Settings.integer("uploads", 4, 1, 32);
    private static final boolean TIME_DETAIL = Settings.flag("detailTimings", false);
    private static final Object lock = new Object();
    private static final SectionMesh EMPTY = new SectionMesh(), UNLOAD = new SectionMesh();
    private static Map<Long, SectionMesh> changes = new HashMap<>();
    private static final Map<Long, SectionMesh> current = new HashMap<>(), gpu = new HashMap<>();
    private static final HashSet<Long> pending = new HashSet<>();
    private static final SecondaryTerrain secondary = new SecondaryTerrain();
    static final WorldHorizon horizon = new WorldHorizon();
    private static ByteBuffer staging;
    public static volatile long epoch = 1;
    private static long gpuEpoch;
    private static int lastX = Integer.MIN_VALUE, lastY, lastZ;

    public static void terrainChanged(net.minecraft.client.world.ClientWorld world, int x, int z, boolean packet) {
        if (net.minecraft.client.MinecraftClient.getInstance().world == world)
            horizon.terrainChanged(x,z,packet);
    }

    public static void clear() {
        SpectralClient.forgetView();
        synchronized (lock) {
            ++epoch;
            changes.clear();
        }
    }

    public static void publish(long ownerEpoch, BlockPos pos, ChunkBuilder.ChunkData data) {
        if (ownerEpoch != epoch) return;
        SectionMesh mesh = ((SectionMesh.Owner)data).spectralgi$mesh();
        publish(ownerEpoch, ChunkSectionPos.fromBlockPos(pos.asLong()), mesh);
    }

    /** BuiltChunk.clear() recycles a slot, even on a simple camera move. It is never a block edit. */
    public static void unload(long ownerEpoch, BlockPos pos) {
        unload(ownerEpoch, ChunkSectionPos.fromBlockPos(pos.asLong()));
    }

    static void unload(long ownerEpoch, long key) {
        synchronized (lock) {
            if (ownerEpoch == epoch) changes.put(key, UNLOAD);
        }
    }

    static void publish(long ownerEpoch, long key, SectionMesh mesh) {
        synchronized (lock) {
            if (ownerEpoch == epoch) changes.put(key, mesh == null || mesh.quadCount == 0 ? EMPTY : mesh);
        }
    }

    static void sync(net.minecraft.client.render.Camera camera,int lines,org.joml.Matrix4f projection) {
        BlockPos pos=camera.getBlockPos();
        DetailAtlas pool = DetailAtlas.live;
        if (gpuEpoch != epoch) {
            NativeBridge.reset();
            if (pool != null) pool.reset();
            LiveEntities.worldReset();
            horizon.clear();
            secondary.clear();
            gpu.values().forEach(m -> m.resident = false);
            gpu.clear();
            current.clear();
            pending.clear();
            lastX = Integer.MIN_VALUE;
            gpuEpoch = epoch;
        }
        Map<Long, SectionMesh> batch = null;
        synchronized (lock) {
            if (!changes.isEmpty()) { batch = changes; changes = new HashMap<>(); }
        }
        if (batch != null) for (var entry : batch.entrySet()) {
            long key = entry.getKey();
            SectionMesh mesh = entry.getValue();
            SectionMesh previous;
            if (mesh == EMPTY || mesh == UNLOAD) {
                previous = current.remove(key);
                pending.remove(key);
                // A real deletion (the section's last block is gone) is part of the recorded scene state: replay
                // removes it (count 0). Sections leaving the camera's range are not deletions and are not recorded.
                if (mesh == EMPTY && gpu.containsKey(key) && Cinema.recording()) {
                    synchronized (Cinema.pendingChanges) {
                        Cinema.pendingChanges.add(new SceneSnapshot.Section(ChunkSectionPos.unpackX(key), ChunkSectionPos.unpackY(key),
                                ChunkSectionPos.unpackZ(key), 0, ByteBuffer.allocateDirect(0)));
                    }
                }
                evict(key);
            } else {
                previous = current.put(key, mesh);
                pending.add(key);
            }
            boolean audit = TIME_DETAIL && Cinema.recording();
            if (audit) SpectralClient.LOG.info("Recording terrain {} {} {} {}",
                    ChunkSectionPos.unpackX(key), ChunkSectionPos.unpackY(key), ChunkSectionPos.unpackZ(key),
                    mesh == EMPTY ? "removed" : mesh == UNLOAD ? "unloaded" : previous == null ? "added" : "rebuild");
            // Only real changes to the packed seam need to resubmit an otherwise untouched
            // neighbour. A pending mesh will already read the final contacts when packed.
            SectionMesh replacement = mesh == EMPTY || mesh == UNLOAD ? null : mesh;
            for (int side = 0; side < 6; ++side) {
                long next = neighbour(key, side);
                SectionMesh other = gpu.get(next);
                if (other == null || pending.contains(next) || other != current.get(next)) continue;
                Contacts.Index faces = other.faces();
                int opposite = side ^ 1;
                if (faces.samplesFluid(opposite) || (faces.touches(opposite)
                        && faces.changesAcross(opposite, previous == null ? null : previous.faces(),
                                replacement == null ? null : replacement.faces()))) {
                    if (audit) SpectralClient.LOG.info("Recording terrain {} {} {} {}",
                            ChunkSectionPos.unpackX(next), ChunkSectionPos.unpackY(next), ChunkSectionPos.unpackZ(next),
                            faces.samplesFluid(opposite) ? "emitter" : "contact");
                    pending.add(next);
                }
            }
        }
        int x = pos.getX() >> 4, y = pos.getY() >> 4, z = pos.getZ() >> 4;
        if (x != lastX || y != lastY || z != lastZ) {
            lastX = x; lastY = y; lastZ = z;
            for (long k : new ArrayList<>(gpu.keySet())) if (!inRange(k)) evict(k);
            for (long k : current.keySet()) if (inRange(k) && gpu.get(k) != current.get(k)) pending.add(k);
        }
        boolean measure = TIME_DETAIL && pool != null;
        long before = measure ? System.nanoTime() : 0;
        if (pool != null) pool.tick(pos.getX(),pos.getY(),pos.getZ(),lines,projection.m11(),camera,projection.m00());
        long afterTick = measure ? System.nanoTime() : 0;
        if (pending.isEmpty() && (pool == null || !pool.redirecting())) return;
        pending.removeIf(k -> !inRange(k));
        var order = new ArrayList<>(pending);
        if (pool != null) pool.collect(order,pending);
        order.sort(Comparator.comparingInt(Scene::distanceSquared));
        int limit = uploadLimit();
        long budget = 2_000_000L * Film.loadScale();
        long start = System.nanoTime();
        int redirects = 0, faces = 0;
        long packing = 0, binding = 0, upload = 0;
        int n = 0;
        for (long k : order) {
            if (heldForQa(k)) continue;
            SectionMesh mesh = current.get(k);
            // Texture residency belongs to the live atlas. Rebinding a slot
            // does not change a recorded world. Real edits (including changes
            // to boundary contacts) always win over a coincident promotion.
            boolean redirect = pool != null && !pending.contains(k);
            long lookup = measure ? System.nanoTime() : 0;
            int bytes = Math.multiplyExact(mesh.quadCount, SectionMesh.QUAD_BYTES);
            if (staging == null || staging.capacity() < bytes) {
                if (staging != null) MemoryUtil.memFree(staging);
                staging = MemoryUtil.memAlloc(bytes + bytes / 4).order(ByteOrder.nativeOrder());
            }
            int packedQuads = pack(k, mesh, staging);
            if (!redirect && Cinema.recording()) {
                ByteBuffer copy = ByteBuffer.allocateDirect(staging.remaining()).order(ByteOrder.nativeOrder());
                copy.put(staging.duplicate()).flip();
                if (pool != null) pool.record(copy,packedQuads);
                synchronized (Cinema.pendingChanges) {
                    Cinema.pendingChanges.add(new SceneSnapshot.Section(ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k),
                            ChunkSectionPos.unpackZ(k), packedQuads, copy));
                }
            }
            long packed = measure ? System.nanoTime() : 0;
            int[] cutouts=pool==null ? null : pool.bind(k,ChunkSectionPos.unpackX(k),ChunkSectionPos.unpackY(k),
                    ChunkSectionPos.unpackZ(k),staging,packedQuads);
            long bound = measure ? System.nanoTime() : 0;
            NativeBridge.section(ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k),
                    staging, packedQuads);
            mesh.uploadedQuads = packedQuads;
            mesh.promotedCutouts = cutouts;
            if (measure) {
                packing += packed - lookup;
                binding += bound - packed;
                upload += System.nanoTime() - bound;
                if (redirect) ++redirects;
                faces += packedQuads;
            }
            SectionMesh prev = gpu.put(k, mesh);
            if (prev != null) prev.resident = false;
            else horizon.detailChanged(ChunkSectionPos.unpackX(k),ChunkSectionPos.unpackZ(k));
            mesh.resident = true;
            pending.remove(k);
            if (++n >= limit || System.nanoTime() - start > budget) break;
        }
        if (measure && n != 0) SpectralClient.LOG.info(
                "Detail CPU sections={} redirects={} faces={} tickUs={} sortUs={} packUs={} bindUs={} submitUs={} totalUs={}",
                n, redirects, faces, (afterTick-before)/1000, (start-afterTick)/1000,
                packing/1000, binding/1000, upload/1000, (System.nanoTime()-before)/1000);
    }

    /** Pack into either the reusable upload buffer or the snapshot's final, independently owned buffer. */
    private static int pack(long k, SectionMesh mesh, ByteBuffer buffer) {
        Contacts.Index[] around = new Contacts.Index[6];
        for (int side = 0; side < 6; ++side) {
            SectionMesh other = current.get(neighbour(k, side));
            if (other != null) around[side] = other.faces();
        }
        mesh.write(buffer, around);
        EmitterMedia.terrain(buffer, mesh.quadCount,
                ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k));
        TerrainCodec.groupPanels(buffer);
        return buffer.remaining() / SectionMesh.QUAD_BYTES;
    }

    /** Packed copies (shared-face media included) of every built section within `radius` sections of the camera. */
    static java.util.List<SceneSnapshot.Section> snapshot(int radius) {
        var out = new ArrayList<SceneSnapshot.Section>();
        for (var e : current.entrySet()) {
            long k = e.getKey();
            if (Math.abs(ChunkSectionPos.unpackX(k) - lastX) > radius || Math.abs(ChunkSectionPos.unpackZ(k) - lastZ) > radius
                    || Math.abs(ChunkSectionPos.unpackY(k) - lastY) > Math.max(radius, Y_RADIUS)) continue;
            SectionMesh mesh = e.getValue();
            if (mesh == null || mesh.quadCount == 0) continue;
            int bytes = Math.multiplyExact(mesh.quadCount, SectionMesh.QUAD_BYTES);
            ByteBuffer exact = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
            int packedQuads = pack(k, mesh, exact);
            out.add(new SceneSnapshot.Section(ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k),
                    packedQuads, exact.slice().order(ByteOrder.nativeOrder())));
        }
        return out;
    }

    /** side: 2*axis for the section before this one along x, y or z, 2*axis+1 for the one after it. */
    private static long neighbour(long k, int side) {
        int step = (side & 1) == 0 ? -1 : 1, axis = side >> 1;
        return ChunkSectionPos.asLong(ChunkSectionPos.unpackX(k) + (axis == 0 ? step : 0),
                ChunkSectionPos.unpackY(k) + (axis == 1 ? step : 0), ChunkSectionPos.unpackZ(k) + (axis == 2 ? step : 0));
    }

    private static void evict(long k) {
        SectionMesh old = gpu.remove(k);
        if (old == null) return;
        if (DetailAtlas.live != null) DetailAtlas.live.remove(k);
        old.resident = false;
        old.promotedCutouts = null;
        horizon.detailChanged(ChunkSectionPos.unpackX(k),ChunkSectionPos.unpackZ(k));
        NativeBridge.remove(ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k));
    }

    // QA only (-Dspectralgi.qaHoldNear=N): sections within N-1 of the camera section are never handed to
    // the tracer, as if their upload were still pending; vanilla keeps drawing them.
    private static final int QA_HOLD = Integer.getInteger("spectralgi.qaHoldNear", 0);
    private static boolean heldForQa(long k) {
        return QA_HOLD > 0 && Math.abs(ChunkSectionPos.unpackX(k) - lastX) < QA_HOLD
                && Math.abs(ChunkSectionPos.unpackZ(k) - lastZ) < QA_HOLD && Math.abs(ChunkSectionPos.unpackY(k) - lastY) < QA_HOLD;
    }

    private static boolean inRange(long k) {
        return Math.abs(ChunkSectionPos.unpackX(k) - lastX) <= RADIUS
                && Math.abs(ChunkSectionPos.unpackZ(k) - lastZ) <= RADIUS
                && Math.abs(ChunkSectionPos.unpackY(k) - lastY) <= Y_RADIUS;
    }

    private static int distanceSquared(long k) {
        int x = ChunkSectionPos.unpackX(k) - lastX, y = ChunkSectionPos.unpackY(k) - lastY, z = ChunkSectionPos.unpackZ(k) - lastZ;
        return x*x + y*y + z*z;
    }

    /** World-space box of the sections the tracer may hold (min x, y, z, max x, y, z), or null before the first sync. */
    static double[] tracedBox() {
        if (lastX == Integer.MIN_VALUE) return null;
        return new double[]{(lastX - RADIUS) * 16.0, (lastY - Y_RADIUS) * 16.0, (lastZ - RADIUS) * 16.0,
                            (lastX + RADIUS + 1) * 16.0, (lastY + Y_RADIUS + 1) * 16.0, (lastZ + RADIUS + 1) * 16.0};
    }

    /** Every frame before sync: the traced radius for the game's render distance (chunks). A change re-checks residency. */
    static void setRenderDistance(int chunks) {
        renderDistance = Math.max(1, chunks);
        int r = traceSetting > 0 ? traceSetting : Math.max(2, Math.min(AUTO_MAX, renderDistance));
        r = Math.max(r, Math.min(NEAR, renderDistance));
        if (r != RADIUS) {
            RADIUS = r;
            Y_RADIUS = Math.min(r + 1, 8);
            lastX = Integer.MIN_VALUE;          // next sync evicts / queues by the new range
        }
    }
    static int radius() { return RADIUS; }
    static int renderRange() { return renderDistance * 16; }
    /** The traced region reaches vanilla's render distance: nothing beyond it is drawn, the trace needs no fade-out. */
    static boolean coversRenderDistance() { return RADIUS >= renderDistance; }
    /** Strict-tier distance in blocks (camera paths beyond it use the far tier), or 0 when the whole region is strict. */
    static float tierDistance() { return NEAR >= RADIUS ? 0.f : NEAR * 16.f; }

    static int count() { return gpu.size() + horizon.count(); }
    // Coverage fade (pathtrace.cu): ends at this max-axis distance. With the whole render distance traced it lies beyond
    // the traced box (vanilla's fog ends the view, applied in the composite); otherwise it ends inside the box and the
    // far field (FarField) shades what lies beyond.
    static float coverageRadius() { return (coversRenderDistance() ? RADIUS + 4 : RADIUS) * 16.f; }
    static float coverageBand() { return coversRenderDistance() ? 16.f : Math.max(8.f, RADIUS * 16.f * .2f); }
    /** Light table radius (blocks): the lamps of every traced section (native: 48 at least, light grid level 1 at most). */
    static float lightRange() { return (RADIUS + 1) * 16.f; }
    static int quads() { return horizon.faces() + gpu.values().stream().mapToInt(m -> m.uploadedQuads).sum(); }
    static boolean streaming() {
        return !pending.isEmpty() || horizon.pending() || DetailAtlas.live != null && DetailAtlas.live.pending();
    }
    static boolean rebuilding() { return secondary.pending(); }
    static boolean pending() { return streaming() || rebuilding(); }
    private static int uploadLimit() { return Math.min(32, UPLOADS * Film.loadScale()); }
    /** Only resident sections with no outstanding mesh edits can disambiguate
     * a depth hit on a low-resolution cutout from newly arrived terrain. */
    static void detailMasks(int x,int y,int z,int[][] output) {
        synchronized (lock) {
            int i=0;
            for (int k=z-1;k<=z+1;++k) for (int j=y-1;j<=y+1;++j) for (int u=x-1;u<=x+1;++u) {
                long key=ChunkSectionPos.asLong(u,j,k);
                SectionMesh mesh=gpu.get(key);
                output[i++]=mesh!=null && mesh.promotedCutouts!=null && mesh==current.get(key)
                        && !pending.contains(key) && !changes.containsKey(key) ? mesh.promotedCutouts : null;
            }
        }
    }

    static boolean resident(int x, int y, int z) {
        return gpu.containsKey(ChunkSectionPos.asLong(x,y,z));
    }
    static boolean hasSection(int x, int y, int z) {
        return current.containsKey(ChunkSectionPos.asLong(x, y, z));
    }
    private static int scanRadius() {
        return SecondaryTerrain.mode == 2 ? Math.max(RADIUS, Math.min(renderDistance, 16)) : RADIUS;
    }
    private static int scanHeight() { return SecondaryTerrain.mode == 2 ? 16 : Y_RADIUS; }
    static void fillSecondary(net.minecraft.client.MinecraftClient client, BlockPos eye) {
        if (TerrainProvider.VANILLA && pending.size() < uploadLimit() * 6)
            secondary.update(client.world, client.worldRenderer, eye, scanRadius(), scanHeight());
    }
    static void scheduleSecondary(net.minecraft.client.MinecraftClient client, int budget, SecondaryTerrain.Queue tasks) {
        if (client.world == null || gpuEpoch != epoch || lastX == Integer.MIN_VALUE || pending.size() >= uploadLimit() * 6) return;
        secondary.scan(client.world, client.gameRenderer.getCamera().getBlockPos(), scanRadius(), scanHeight(), budget, tasks);
    }
    static void syncHorizon(net.minecraft.client.world.ClientWorld world, BlockPos pos) {
        horizon.sync(world, pos, renderDistance, RADIUS, Y_RADIUS);
    }
    static void dispose() {
        horizon.clear();
        secondary.clear();
        if (staging != null) MemoryUtil.memFree(staging);
        staging = null;
    }
}
