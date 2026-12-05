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

/** Worker threads publish only successful vanilla builds. All GPU ownership stays on the render thread. */
public final class Scene {
    // Distance tiers. NEAR (config radius, default 5 sections) is the strict tier: full path tracing. The traced region
    // itself follows the game's render distance (config traceRadius: 0 = auto, at most AUTO_MAX; n = fixed), so
    // everything vanilla draws is traced; between NEAR and it the camera paths use the far tier (Params.tierBounces).
    static final int NEAR = Settings.integer("radius", 5, 1, 16);
    static final int AUTO_MAX = Settings.integer("traceRadiusMax", 12, 2, 16);
    static volatile int traceSetting = Settings.integer("traceRadius", 0, 0, 16);
    private static int RADIUS = NEAR, Y_RADIUS = Math.min(NEAR + 1, 8), renderDistance = NEAR;
    private static final int UPLOADS = Settings.integer("uploads", 4, 1, 32);
    private static final Object lock = new Object();
    private static final SectionMesh EMPTY = new SectionMesh();
    private static Map<Long, SectionMesh> changes = new HashMap<>();
    private static final Map<Long, SectionMesh> current = new HashMap<>(), gpu = new HashMap<>();
    private static final HashSet<Long> pending = new HashSet<>();
    private static ByteBuffer staging;
    public static volatile long epoch = 1;
    private static long gpuEpoch;
    private static int lastX = Integer.MIN_VALUE, lastY, lastZ;

    public static void clear() {
        synchronized (lock) {
            ++epoch;
            changes.clear();
        }
    }

    public static void publish(long ownerEpoch, BlockPos pos, ChunkBuilder.ChunkData data) {
        if (ownerEpoch != epoch) return;
        SectionMesh mesh = data == null ? null : ((SectionMesh.Owner)data).spectralgi$mesh();
        long key = ChunkSectionPos.fromBlockPos(pos.asLong());
        synchronized (lock) {
            if (ownerEpoch == epoch) changes.put(key, mesh == null || mesh.quadCount == 0 ? EMPTY : mesh);
        }
    }

    static void sync(BlockPos pos) {
        if (gpuEpoch != epoch) {
            NativeBridge.reset();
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
            if (mesh == EMPTY) {
                current.remove(key);
                pending.remove(key);
                // A real deletion (the section's last block is gone) is part of the recorded scene state: replay
                // removes it (count 0). Sections leaving the camera's range are not deletions and are not recorded.
                if (gpu.containsKey(key) && Cinema.recording()) {
                    synchronized (Cinema.pendingChanges) {
                        Cinema.pendingChanges.add(new SceneSnapshot.Section(ChunkSectionPos.unpackX(key), ChunkSectionPos.unpackY(key),
                                ChunkSectionPos.unpackZ(key), 0, ByteBuffer.allocateDirect(0)));
                    }
                }
                evict(key);
            } else {
                current.put(key, mesh);
                pending.add(key);
            }
            // Faces shared with a block of this section carry its medium (Contacts): refresh the
            // resident neighbours that have transmissive faces on the common boundary.
            for (int side = 0; side < 6; ++side) {
                long next = neighbour(key, side);
                SectionMesh other = gpu.get(next);
                if (other != null && other.faces().touches(side ^ 1) && current.get(next) != null) pending.add(next);
            }
        }
        int x = pos.getX() >> 4, y = pos.getY() >> 4, z = pos.getZ() >> 4;
        if (x != lastX || y != lastY || z != lastZ) {
            lastX = x; lastY = y; lastZ = z;
            for (long k : new ArrayList<>(gpu.keySet())) if (!inRange(k)) evict(k);
            for (long k : current.keySet()) if (inRange(k) && gpu.get(k) != current.get(k)) pending.add(k);
        }
        if (pending.isEmpty()) return;
        pending.removeIf(k -> !inRange(k));
        var order = new ArrayList<>(pending);
        order.sort(Comparator.comparingInt(Scene::distanceSquared));
        long start = System.nanoTime();
        int n = 0;
        for (long k : order) {
            if (heldForQa(k)) continue;
            SectionMesh mesh = current.get(k);
            int bytes = Math.multiplyExact(mesh.quadCount, SectionMesh.QUAD_BYTES);
            if (staging == null || staging.capacity() < bytes) {
                if (staging != null) MemoryUtil.memFree(staging);
                staging = MemoryUtil.memAlloc(bytes + bytes / 4).order(ByteOrder.nativeOrder());
            }
            Contacts.Index[] around = new Contacts.Index[6];
            for (int side = 0; side < 6; ++side) {
                SectionMesh other = current.get(neighbour(k, side));
                if (other != null) around[side] = other.faces();
            }
            mesh.write(staging, around);
            EmitterMedia.mark(staging, mesh.quadCount, ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k));
            NativeBridge.section(ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k),
                    staging, mesh.quadCount);
            if (Cinema.recording()) {
                ByteBuffer copy = ByteBuffer.allocateDirect(mesh.quadCount * SectionMesh.QUAD_BYTES).order(ByteOrder.nativeOrder());
                ByteBuffer src = staging.duplicate(); src.position(0).limit(copy.capacity()); copy.put(src).flip();
                synchronized (Cinema.pendingChanges) {
                    Cinema.pendingChanges.add(new SceneSnapshot.Section(ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k),
                            ChunkSectionPos.unpackZ(k), mesh.quadCount, copy));
                }
            }
            SectionMesh prev = gpu.put(k, mesh);
            if (prev != null) prev.resident = false;
            mesh.resident = true;
            pending.remove(k);
            if (++n >= UPLOADS || System.nanoTime() - start > 2_000_000L) break;
        }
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
            Contacts.Index[] around = new Contacts.Index[6];
            for (int side = 0; side < 6; ++side) {
                SectionMesh other = current.get(neighbour(k, side));
                if (other != null) around[side] = other.faces();
            }
            ByteBuffer buffer = ByteBuffer.allocateDirect(mesh.quadCount * SectionMesh.QUAD_BYTES + 64).order(ByteOrder.nativeOrder());
            mesh.write(buffer, around);
            EmitterMedia.mark(buffer, mesh.quadCount, ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k));
            ByteBuffer exact = ByteBuffer.allocateDirect(mesh.quadCount * SectionMesh.QUAD_BYTES).order(ByteOrder.nativeOrder());
            ByteBuffer src = buffer.duplicate(); src.position(0).limit(exact.capacity()); exact.put(src).flip();
            out.add(new SceneSnapshot.Section(ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k), mesh.quadCount, exact));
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
        old.resident = false;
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
    /** The traced region reaches vanilla's render distance: nothing beyond it is drawn, the trace needs no fade-out. */
    static boolean coversRenderDistance() { return RADIUS >= renderDistance; }
    /** Strict-tier distance in blocks (camera paths beyond it use the far tier), or 0 when the whole region is strict. */
    static float tierDistance() { return NEAR >= RADIUS ? 0.f : NEAR * 16.f; }

    static int count() { return gpu.size(); }
    // Coverage fade (pathtrace.cu): ends at this max-axis distance. With the whole render distance traced it lies beyond
    // the traced box (vanilla's fog ends the view, applied in the composite); otherwise it ends inside the box and the
    // far field (FarField) shades what lies beyond.
    static float coverageRadius() { return (coversRenderDistance() ? RADIUS + 4 : RADIUS) * 16.f; }
    static float coverageBand() { return coversRenderDistance() ? 16.f : Math.max(8.f, RADIUS * 16.f * .2f); }
    /** Light table radius (blocks): the lamps of every traced section (native: 48 at least, light grid level 1 at most). */
    static float lightRange() { return (RADIUS + 1) * 16.f; }
    static int quads() { return gpu.values().stream().mapToInt(m -> m.quadCount).sum(); }
    static boolean pending() { return !pending.isEmpty(); }
    static void dispose() {
        if (staging != null) MemoryUtil.memFree(staging);
        staging = null;
    }
}
