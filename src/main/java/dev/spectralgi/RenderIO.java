package dev.spectralgi;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.GZIPOutputStream;

/** Shared binary I/O. Large atlases and film buffers never need a second full-size heap allocation. */
final class RenderIO {
    static final int CHUNK = 64 * 1024;
    private final byte[] scratch = new byte[CHUNK];

    interface Writer { void write(DataOutputStream out) throws IOException; }
    private interface Wrapper { OutputStream wrap(OutputStream out) throws IOException; }

    static void replace(Path path, Writer writer) throws IOException {
        replace(path, true, writer);
    }

    static void replace(Path path, boolean gzip, Writer writer) throws IOException {
        publish(path, gzip ? out -> new GZIPOutputStream(out, CHUNK) : out -> out, true, writer);
    }

    /** Create a new uncompressed file without replacing a concurrent writer's result. */
    static void create(Path path, Writer writer) throws IOException {
        publish(path, out -> out, false, writer);
    }

    static void checkpoint(Path path, long bytes, Writer writer) throws IOException {
        int workers = Math.min(8, Runtime.getRuntime().availableProcessors() / 2);
        if (bytes < 16L * CheckpointStream.BLOCK || workers < 2) replace(path, writer);
        else publish(path, out -> new CheckpointStream(out, workers), true, writer);
    }

    private static void publish(Path path, Wrapper wrapper, boolean replace, Writer writer) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, ".sg-", ".part");
        try {
            try (var file = Files.newOutputStream(tmp);
                 var out = new DataOutputStream(new BufferedOutputStream(wrapper.wrap(file), CHUNK))) {
                writer.write(out);
            }
            if (!replace) {
                Files.move(tmp, path);
                return;
            }
            promote(tmp, path);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void promote(Path tmp, Path path) throws IOException {
        try {
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static int bytes(int w, int h, int stride) throws IOException {
        if (w <= 0 || h <= 0 || w > 32768 || h > 32768 || (long) w * h * stride > Integer.MAX_VALUE)
            throw new IOException("Invalid image dimensions " + w + "x" + h);
        return w * h * stride;
    }

    static int quadBytes(int count) throws IOException {
        if (count < 0 || count > Integer.MAX_VALUE / 100) throw new IOException("Invalid quad count " + count);
        return count * 100;
    }

    void write(DataOutputStream out, ByteBuffer buffer, int expected) throws IOException {
        if (buffer == null || buffer.limit() < expected) throw new IOException("Incomplete render buffer");
        ByteBuffer b = buffer.duplicate().position(0).limit(expected);
        while (b.hasRemaining()) {
            int size = Math.min(b.remaining(), scratch.length);
            b.get(scratch, 0, size);
            out.write(scratch, 0, size);
        }
    }

    ByteBuffer read(DataInputStream in, int size) throws IOException {
        if (size < 0) throw new IOException("Invalid buffer length");
        int first = Math.min(scratch.length, size);
        in.readFully(scratch, 0, first);
        ByteBuffer b = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        b.put(scratch, 0, first);
        readInto(in, b);
        return b;
    }

    void readInto(DataInputStream in, ByteBuffer b) throws IOException {
        while (b.hasRemaining()) {
            int n = Math.min(scratch.length, b.remaining());
            in.readFully(scratch, 0, n);
            b.put(scratch, 0, n);
        }
        b.flip();
    }

    ByteBuffer sized(DataInputStream in, int expected) throws IOException {
        return sized(in, expected, false);
    }

    ByteBuffer sized(DataInputStream in, int expected, boolean skip) throws IOException {
        int length = in.readInt();
        if (length != expected) throw new IOException("Expected " + expected + " bytes, found " + length);
        if (!skip) return read(in, length);
        in.skipNBytes(length);
        return null;
    }
}
