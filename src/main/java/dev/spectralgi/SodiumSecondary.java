package dev.spectralgi;

import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Map;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.ChunkSectionPos;

/** Append off-screen mesh work to Sodium's own bounded queues before asynchronous submission.
 * Never modify a section, job token, visibility list or upload result. Render thread only. */
public final class SodiumSecondary {
    private SodiumSecondary() {}

    private static Access access;
    private static boolean disabled;

    private static final class Access {
        final Method disposed, pending, job, capacity;
        final Enum<?> initial, rebuild;
        final boolean flags;

        Access(Class<?> task) throws ReflectiveOperationException {
            var section = Class.forName("net.caffeinemc.mods.sodium.client.render.chunk.RenderSection");
            disposed = section.getMethod("isDisposed");
            pending = section.getMethod("getPendingUpdate");
            flags = pending.getReturnType() == int.class;
            job = section.getMethod(flags ? "getRunningJob" : "getTaskCancellationToken");
            capacity = task.getMethod(flags ? "queueSizeLimit" : "getMaximumQueueSize");
            initial = (Enum<?>)task.getField("INITIAL_BUILD").get(null);
            rebuild = (Enum<?>)task.getField(flags ? "ALWAYS_DEFER" : "REBUILD").get(null);
        }

        Enum<?> task(Object section) {
            try {
                Object update = pending.invoke(section);
                if (flags) {
                    // Sodium 0.8.15 ChunkUpdateTypes. Leave standalone translucent sorts alone.
                    int bits = (int)update;
                    update = (bits & 8) != 0 ? initial : (bits & 2) != 0 ? rebuild : null;
                } else if (update != initial && update != rebuild) {
                    // 0.6.13 requires that the section's enum match its destination queue.
                    if (!(update instanceof Enum<?> e) || !e.name().equals("IMPORTANT_REBUILD")) return null;
                }
                if (update == null || job.invoke(section) != null || (boolean)disposed.invoke(section)) return null;
                return (Enum<?>)update;
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException(ex);
            }
        }

        boolean offer(Object section, Map<?, ArrayDeque<Object>> queues) {
            Enum<?> task = task(section);
            if (task == null) return false;
            var queue = queues.get(task);
            if (queue == null) return false;
            for (var existing : queues.values()) if (existing.contains(section)) return false;
            try {
                if (queue.size() >= (int)capacity.invoke(task)) return false;
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException(ex);
            }
            queue.addLast(section);
            return true;
        }
    }

    public static void schedule(Long2ReferenceMap<?> sections, Map<?, ArrayDeque<Object>> queues) {
        if (disabled || !SecondaryTerrain.enabled() || !SpectralClient.capturingTerrain()
                || queues == null || queues.isEmpty()) return;
        try {
            int budget = SecondaryTerrain.builds();
            for (var queue : queues.values()) if ((budget -= queue.size()) <= 0) return;
            if (access == null) access = new Access(queues.keySet().iterator().next().getClass());
            Scene.scheduleSecondary(MinecraftClient.getInstance(), budget, (pos, empty) -> {
                long key = ChunkSectionPos.asLong(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
                Object section = sections.get(key);
                return section != null && access.offer(section, queues);
            });
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            disabled = true;
            SpectralClient.LOG.warn("Cannot schedule off-screen Sodium terrain. Using visible meshes only", ex);
        }
    }
}
