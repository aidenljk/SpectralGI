package dev.spectralgi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPOutputStream;

/**
 * Compress a large film in independent gzip members. The reader sees
 * the same byte stream as for a small, single-member checkpoint.
 * Only the caller writes to the file, in submission order.
 */
final class CheckpointStream extends OutputStream {
    static final int BLOCK = 1 << 20;
    private final OutputStream out;
    private final ExecutorService workers;
    private final int limit;
    private final ArrayDeque<Future<Member>> pending = new ArrayDeque<>();
    private Member current = new Member();
    private boolean closed, failed, emitted;

    private static final class Member {
        final byte[] raw = new byte[BLOCK];
        final ByteArrayOutputStream encoded = new ByteArrayOutputStream(BLOCK + 1024);
        int size;

        Member compress() throws IOException {
            encoded.reset();
            try (var gzip = new GZIPOutputStream(encoded, RenderIO.CHUNK)) {
                gzip.write(raw, 0, size);
            }
            size = 0;
            return this;
        }
    }

    CheckpointStream(OutputStream out, int parallelism) {
        this.out = Objects.requireNonNull(out);
        limit = parallelism + 2;
        workers = Executors.newFixedThreadPool(parallelism,
                Thread.ofPlatform().daemon(true).name("SpectralGI film writer ", 1).factory());
    }

    private Member drain() throws IOException {
        Member member;
        try {
            member = pending.removeFirst().get();
            member.encoded.writeTo(out);
        } catch (InterruptedException e) {
            failed = true;
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while writing film");
        } catch (ExecutionException e) {
            failed = true;
            throw new IOException("Could not compress film", e.getCause());
        } catch (IOException e) {
            failed = true;
            throw e;
        }
        emitted = true;
        return member;
    }

    private void submit() throws IOException {
        pending.addLast(workers.submit(current::compress));
        current = pending.size() >= limit ? drain() : new Member();
    }

    private void checkOpen() throws IOException {
        if (closed || failed) throw new IOException("Closed film writer");
    }

    @Override public void write(int b) throws IOException {
        checkOpen();
        current.raw[current.size++] = (byte)b;
        if (current.size == BLOCK) submit();
    }

    @Override public void write(byte[] data, int off, int len) throws IOException {
        checkOpen();
        Objects.checkFromIndexSize(off, len, data.length);
        while (len > 0) {
            int n = Math.min(len, BLOCK - current.size);
            System.arraycopy(data, off, current.raw, current.size, n);
            current.size += n;
            off += n;
            len -= n;
            if (current.size == BLOCK) submit();
        }
    }

    @Override public void flush() throws IOException {
        checkOpen();
        if (current.size != 0) submit();
        while (!pending.isEmpty()) drain();
        out.flush();
    }

    @Override public void close() throws IOException {
        if (closed) return;
        try (out) {
            if (!failed) {
                if (!emitted && pending.isEmpty() && current.size == 0) submit();
                flush();
            }
        } finally {
            workers.shutdownNow();
            closed = true;
        }
    }
}
