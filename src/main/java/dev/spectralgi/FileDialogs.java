package dev.spectralgi;

import java.nio.file.Path;
import java.util.function.Consumer;
import net.minecraft.client.MinecraftClient;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

/**
 * Native open / save dialogs (LWJGL tinyfd, shipped with the game) for job export and import. The dialog runs on
 * its own thread (the game keeps drawing); the answer is handed to the render thread. null = cancelled.
 */
final class FileDialogs {
    private FileDialogs() {}

    static void open(String title, Path folder, Consumer<Path> done) { run(title, folder, false, done); }
    static void save(String title, Path file, Consumer<Path> done) { run(title, file, true, done); }

    private static void run(String title, Path start, boolean save, Consumer<Path> done) {
        Thread t = new Thread(() -> {
            String chosen = null; boolean failed = false;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                PointerBuffer filters = stack.mallocPointer(2);
                filters.put(stack.UTF8("*.sgjob")); filters.put(stack.UTF8("*.zip")); filters.flip();
                String path = start.toAbsolutePath().toString();
                chosen = save ? TinyFileDialogs.tinyfd_saveFileDialog(title, path, filters, "SpectralGI job (*.sgjob)")
                              : TinyFileDialogs.tinyfd_openFileDialog(title, path + java.io.File.separator, filters, "SpectralGI job (*.sgjob)", false);
            } catch (Throwable e) {
                SpectralClient.LOG.warn("File dialog unavailable", e); failed = true;
            }
            // without a dialog an export still goes to its default file (spectralgi/exports/<id>.sgjob)
            final Path result = chosen != null ? Path.of(chosen) : failed && save ? start : null;
            MinecraftClient.getInstance().execute(() -> done.accept(result));
        }, "SpectralGI file dialog");
        t.setDaemon(true);
        t.start();
    }
}
