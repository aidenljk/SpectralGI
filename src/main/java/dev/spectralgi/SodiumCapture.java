package dev.spectralgi;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.util.math.ChunkSectionPos;

/**
 * Read only the documented representation of a completed terrain result. Native buffers are
 * owned by Sodium. Copy on the meshing thread, then publish only results that survive the
 * manager's stale-task checks. No readback from OpenGL and no second geometry builder.
 */
public final class SodiumCapture {
    private SodiumCapture() {}
    public record Result(long epoch, long position, SectionMesh mesh) {}
    public interface Owner { Result spectralgi$result(); }
    private static final AtomicBoolean failure = new AtomicBoolean();
    private static boolean ready;

    /** Render thread, after the world and atlas exist. A camera above the
     * build height can go a whole session without receiving a visible mesh.
     * Validate the installed adapter directly so the sky, saved terrain and
     * secondary section queue can start in that case too. */
    public static boolean available() {
        if (failure.get()) return false;
        if (!ready) {
            try {
                if (!Owner.class.isAssignableFrom(Access.OUTPUT))
                    throw new IllegalStateException("Sodium output hook is missing");
                ready = true;
                SpectralClient.LOG.info("Tracing Sodium {} terrain with compact vertices", TerrainProvider.SODIUM);
            } catch (LinkageError | RuntimeException e) {
                disable(e);
            }
        }
        return ready && !failure.get();
    }

    private static void disable(Throwable cause) {
        if (failure.compareAndSet(false, true))
            SpectralClient.LOG.warn("Sodium terrain unavailable. Keeping the raster renderer", cause);
    }

    // Public accessors only. Resolve once, lazily after all mixins have been applied. The surrounding
    // project compiles on the stock 1.21.1 classpath, with no compile or runtime dependency on Sodium.
    private static final class Access {
        static final String ROOT = "net.caffeinemc.mods.sodium.client.";
        static final Class<?> OUTPUT;
        static final Field RENDER, MESHES;
        static final Method X, Y, Z, VERTICES, BUFFER, CUTOUT, TRANSLUCENT;
        static {
            try {
                OUTPUT = Class.forName(ROOT + "render.chunk.compile.ChunkBuildOutput");
                RENDER = OUTPUT.getField("render");
                MESHES = OUTPUT.getField("meshes");
                var section = RENDER.getType();
                X = section.getMethod("getChunkX");
                Y = section.getMethod("getChunkY");
                Z = section.getMethod("getChunkZ");
                var pass = Class.forName(ROOT + "render.chunk.terrain.TerrainRenderPass");
                CUTOUT = pass.getMethod("supportsFragmentDiscard");
                TRANSLUCENT = pass.getMethod("isTranslucent");
                var mesh = Class.forName(ROOT + "render.chunk.data.BuiltSectionMeshParts");
                VERTICES = mesh.getMethod("getVertexData");
                BUFFER = VERTICES.getReturnType().getMethod("getDirectBuffer");
                var compact = Class.forName(ROOT + "render.chunk.vertex.format.impl.CompactChunkVertex");
                if (compact.getField("STRIDE").getInt(null) != 20 ||
                        compact.getField("POSITION_MAX_VALUE").getInt(null) != 1048576 ||
                        compact.getField("TEXTURE_MAX_VALUE").getInt(null) != 32768)
                    throw new IllegalArgumentException("Unexpected Sodium vertex layout");
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }

    }

    public static Result capture(Object task) {
        if (failure.get()) return null;
        long epoch = Scene.epoch;
        var atlas = SpectralClient.materials;
        if (atlas == null) return null;
        try {
            Object render = Access.RENDER.get(task);
            long pos = ChunkSectionPos.asLong((int)Access.X.invoke(render), (int)Access.Y.invoke(render), (int)Access.Z.invoke(render));
            SectionMesh mesh = new SectionMesh();
            var layers = (Map<?, ?>)Access.MESHES.get(task);
            for (var entry : layers.entrySet()) {
                Object pass = entry.getKey();
                boolean alpha = (boolean)Access.CUTOUT.invoke(pass) || (boolean)Access.TRANSLUCENT.invoke(pass);
                Object storage = Access.VERTICES.invoke(entry.getValue());
                ByteBuffer bytes = (ByteBuffer)Access.BUFFER.invoke(storage);
                mesh.append(TerrainCodec.compact(bytes, alpha ? 4 : 0, atlas::at, atlas.torches));
            }
            return new Result(epoch, pos, mesh);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disable(e);
            return null;
        }
    }

    public static void uploaded(Collection<?> accepted) {
        if (failure.get()) return;
        for (Object task : accepted) {
            if (!(task instanceof Owner owner)) continue; // e.g. index-only transparency sort
            Result result = owner.spectralgi$result();
            if (result == null || result.epoch != Scene.epoch) continue;
            Scene.publish(result.epoch, result.position, result.mesh);
        }
    }
    public static void removed(int x, int y, int z) {
        Scene.unload(Scene.epoch, ChunkSectionPos.asLong(x, y, z));
    }
}
