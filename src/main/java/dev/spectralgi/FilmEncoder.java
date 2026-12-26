package dev.spectralgi;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** One fixed-size RGBA stream. Publish the take only after FFmpeg
 * has received all frames and written the container trailer. */
final class FilmEncoder implements AutoCloseable {
    private final Path target, temporary;
    private final int width, height, bytes, expected;
    private final Process encoder;
    private final WritableByteChannel input;
    private int frames;

    FilmEncoder(String program, Path target, int width, int height, int fps, int expected) throws IOException {
        this.width = width;
        this.height = height;
        this.expected = expected;
        this.target = target;
        bytes = RenderIO.bytes(width, height, 4);
        Path parent = target.toAbsolutePath().getParent();
        temporary = Files.createTempFile(parent, ".recording-", ".mkv");
        try {
            // Keep RGB for the later colour grade. GL delivers bottom-up rows.
            encoder = new ProcessBuilder(program, "-hide_banner", "-loglevel", "error", "-y", "-f", "rawvideo",
                    "-pix_fmt", "rgba", "-s", width + "x" + height, "-r", String.valueOf(fps), "-i", "-",
                    "-vf", "vflip", "-c:v", "libx264rgb", "-preset", "veryfast", "-crf", "5", "-g",
                    String.valueOf(fps), temporary.toString()).redirectErrorStream(true)
                    .redirectOutput(parent.resolve("ffmpeg.log").toFile()).start();
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temporary);
            throw e;
        }
        input = Channels.newChannel(encoder.getOutputStream());
    }

    int frameBytes() { return bytes; }

    void checkFrame(int w, int h) throws IOException {
        if (width != w || height != h)
            throw new IOException("Framebuffer changed from " + width + "x" + height + " to " + w + "x" + h);
        if (!encoder.isAlive()) throw new IOException("FFmpeg ended early, see ffmpeg.log");
    }

    void write(ByteBuffer rgba) throws IOException {
        if (frames >= expected || rgba.remaining() != bytes) throw new IOException("Invalid frame " + frames);
        while (rgba.hasRemaining()) input.write(rgba);
        ++frames;
    }

    void finish() throws IOException {
        if (frames != expected) throw new IOException("Encoded " + frames + " of " + expected + " frames");
        input.close();
        try {
            if (!encoder.waitFor(120, TimeUnit.SECONDS)) throw new IOException("FFmpeg did not finish, see ffmpeg.log");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while finalizing the take", e);
        }
        if (encoder.exitValue() != 0 || Files.size(temporary) == 0)
            throw new IOException("FFmpeg produced no complete video (exit " + encoder.exitValue() + "), see ffmpeg.log");
        RenderIO.promote(temporary, target);
    }

    @Override public void close() throws IOException {
        if (encoder.isAlive()) encoder.destroyForcibly();
        try {
            input.close();
        } finally {
            try {
                if (encoder.isAlive()) encoder.waitFor(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Files.deleteIfExists(temporary);
        }
    }
}
