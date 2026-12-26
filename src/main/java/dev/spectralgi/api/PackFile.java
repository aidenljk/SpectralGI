package dev.spectralgi.api;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Optional file-based pack. Reloads by content (even on file systems with coarse timestamps).
 * A malformed partial write leaves the previous program intact. Deleting the file unloads it.
 */
public final class PackFile {
    private final Path path;
    private byte[] previous;
    private volatile GraphicsProgram current = GraphicsProgram.EMPTY;
    private volatile String error;

    public PackFile(Path path) { this.path = Objects.requireNonNull(path); }
    public GraphicsProgram current() { return current; }
    public String error() { return error; }

    /** Read complete local sources in the given order with one shared size limit.
     * The returned text can be compiled and saved as a single portable file. */
    public static String join(List<Path> files) throws IOException {
        if (files.isEmpty()) throw new IllegalArgumentException("Expected a graphics pack");
        var output = new ByteArrayOutputStream();
        for (int i = 0; i < files.size(); i++) {
            Path path = files.get(i);
            if (!Files.isRegularFile(path)) throw new IOException("Missing graphics pack " + path);
            if (i > 0) output.write("\n---\n".getBytes(StandardCharsets.UTF_8));
            int left = GraphicsProgram.MAX_SOURCE - output.size();
            if (left < 0) throw new IOException("Combined pack exceeds 64 KiB at " + path);
            try (var input = Files.newInputStream(path)) {
                byte[] bytes = input.readNBytes(left + 1);
                if (bytes.length > left) throw new IOException("Combined pack exceeds 64 KiB at " + path);
                output.write(bytes);
            }
        }
        return decode(output.toByteArray());
    }

    private static String decode(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    /** Synchronous. Returns true when the active pack or diagnostic changed. */
    public synchronized boolean reload() {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(GraphicsProgram.MAX_SOURCE + 1);
            if (Arrays.equals(previous, bytes) && error == null) return false;
            if (bytes.length > GraphicsProgram.MAX_SOURCE) throw new IOException("Pack exceeds 64 KiB");
            String text = decode(bytes);
            GraphicsProgram next = GraphicsProgram.compile(text);
            previous = bytes;
            current = next;
            error = null;
            return true;
        } catch (NoSuchFileException missing) {
            if (previous == null && error == null) return false;
            previous = null;
            current = GraphicsProgram.EMPTY;
            error = null;
            return true;
        } catch (IOException | IllegalArgumentException | SecurityException problem) {
            String message = problem.toString();
            if (message.equals(error)) return false;
            error = message;
            return true;
        }
    }
}
