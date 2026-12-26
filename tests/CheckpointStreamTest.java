package dev.spectralgi;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.GZIPInputStream;

/** No native library. The production reader must see a single logical film. */
public final class CheckpointStreamTest {
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void verify(byte[] raw, byte[] compressed) throws IOException {
        try (var g = new GZIPInputStream(new ByteArrayInputStream(compressed), 8192)) {
            byte[] block = new byte[24793];
            for (int i = 0; i < raw.length; ) {
                int n = g.read(block);
                if (n < 0) throw new IOException("Short film");
                check(Arrays.equals(raw, i, i+n, block, 0, n), "Changed film data");
                i += n;
            }
            check(g.read() == -1, "Unexpected trailing bytes");
        }
    }

    static void roundTrip(int length, boolean flush) throws IOException {
        var out = new ByteArrayOutputStream(length + 16384);
        byte[] raw = new byte[length];
        new Random(5421).nextBytes(raw);
        try (var sink = new CheckpointStream(out, 3)) {
            if (length != 0) {
                sink.write(raw[0]);
                sink.write(raw, 1, length / 2);
                if (flush) sink.flush();
                sink.write(raw, 1+length/2, length-1-length/2);
            }
        }
        byte[] compressed = out.toByteArray();
        verify(raw, compressed);
        compressed[compressed.length-8] ^= 1;
        try {
            verify(raw, compressed);
            throw new AssertionError("Expected a checksum failure");
        } catch (java.util.zip.ZipException expected) { }
    }

    static void failSink() throws IOException {
        var broken = new OutputStream() {
            @Override public void write(int b) throws IOException { throw new IOException("disk full"); }
        };
        try (var stream = new CheckpointStream(broken, 2)) {
            stream.write(new byte[6 * CheckpointStream.BLOCK]);
            throw new AssertionError("Failed write was ignored");
        } catch (IOException expected) {
            check("disk full".equals(expected.getMessage()), "Wrong write failure");
        }
    }

    static void film() throws IOException {
        var job = new RenderQueue.Job();
        job.id = "zipped-film";
        Path file = RenderCheckpoint.file(job);
        check(!Files.exists(job.output()), "Use a fresh working directory");
        int w = 640, h = 360;
        RenderCheckpoint cp = RenderCheckpoint.start(job.settings, w, h, "test");
        cp.keep = true;
        byte[] pattern = new byte[w*h*16];
        new Random(512).nextBytes(pattern);
        cp.sum = ByteBuffer.wrap(pattern);
        cp.sq = cp.alb = cp.nor = cp.motion = cp.sum;
        cp.saveExtension(job, w, h, 31, 17.5);
        try {
            RenderIO.checkpoint(file, 5L * pattern.length, out -> {
                out.write(pattern);
                throw new IOException("Interrupted before publication");
            });
            throw new AssertionError("Failed film replaced the previous one");
        } catch (IOException expected) {
            check("Interrupted before publication".equals(expected.getMessage()), "Unexpected error");
        }
        var loaded = RenderCheckpoint.start(job.settings, w, h, "test");
        loaded.read(file, w, h);
        check(loaded.pass == 31 && loaded.seconds == 17.5, "Wrong film counters");
        for (var p : new ByteBuffer[]{loaded.sum, loaded.sq, loaded.alb, loaded.nor, loaded.motion})
            check(p.equals(cp.sum), "Different film plane");
        try (var channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
            channel.truncate(channel.size()-4);
        }
        try {
            loaded.read(file, w, h);
            throw new AssertionError("Truncated film accepted");
        } catch (IOException expected) { }
        Files.delete(file);
        Files.delete(job.output());
    }

    public static void main(String[] args) throws IOException {
        for (int n : new int[]{0, 1, CheckpointStream.BLOCK, CheckpointStream.BLOCK+1,
                               11*CheckpointStream.BLOCK+547})
            roundTrip(n, n % 2 == 1);
        failSink();
        film();
        System.out.println("PASS ordered gzip members, checksums, failed writes and film recovery");
    }
}
