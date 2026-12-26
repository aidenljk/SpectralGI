package dev.spectralgi;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import net.minecraft.client.MinecraftClient;

/** Pin the selected source, compiled tail and blend for the whole job. Only GL work
 * crosses threads. No queue lock is held while waiting for the client. */
final class OfflineShader {
    private OfflineShader() {}

    static FilmPost select(String request) throws IOException {
        String name = OfflineSettings.PACK_REALTIME.equals(request)
                ? ShaderPost.enabled ? ShaderPost.packName : "" : request;
        if (name.isEmpty()) return FilmPost.NONE;
        return pin(ShaderPack.directory(), name, ShaderPost.fullTail, ShaderPost.strength, MinecraftClient.getInstance());
    }

    static FilmPost pin(Path root, String name, boolean full, float strength, Executor client) throws IOException {
        ShaderPack pack;
        try {
            pack = ShaderPack.load(root, name, 0);
        } catch (NoSuchFileException absent) {
            org.slf4j.LoggerFactory.getLogger("SpectralGI").warn("Offline shader pack {} is missing", name);
            return FilmPost.NONE;
        }
        String selection = draw(client, () -> ShaderPost.offlinePasses(pack, full));
        if (selection.isEmpty()) return FilmPost.NONE;
        String key = pack.fingerprint(full, strength, selection);
        return new FilmPost(name, key, (w, h, rgb, depth, camera) -> draw(client, () ->
                ShaderPost.expose(pack, full, strength, selection, rgb, w, h, depth, camera)));
    }

    private static <T> T draw(Executor client, Callable<T> action) throws IOException {
        var task = new FutureTask<>(action);
        client.execute(task);
        try {
            return task.get();
        } catch (InterruptedException stop) {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while applying the shader pack", stop);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Error e) throw e;
            throw new IOException("Cannot apply offline shader pack: " + cause.getMessage(), cause);
        }
    }
}
