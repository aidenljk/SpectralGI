package dev.spectralgi;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.zip.GZIPOutputStream;

/**
 * Stream camera, environment and mesh changes to a cinema recording.
 * No game or graphics context is needed. Writes are synchronous, so the
 * caller may reuse each source buffer as soon as frame() returns. Use one
 * thread. Call finish() explicitly to publish the shot. Closing without
 * finishing discards only this writer's private staging files.
 */
public final class RecordingWriter implements AutoCloseable {
    static final String PREFIX = ".sgi-record-";
    private static final String BASE = "base.sgscene", FRAMES = "frames.bin.gz", TEXTURES = "textures.bin.gz";
    private final RenderIO io = new RenderIO();
    private final Path target, staging;
    private final int width, rows;
    private long pixels;
    private float lastFrame, lastTexture;
    private DataOutputStream frames, textures;
    private CompletableFuture<Void> saving;
    private RecordingDeltas deltas;
    private boolean failed, closed;

    /** Create a new recording. The destination directory must not exist. */
    public static RecordingWriter create(Path directory, SceneSnapshot base) throws IOException {
        return create(directory,base,false);
    }

    /** The render thread owns a detached, immutable snapshot of the world.
     * Start the frame stream while that large snapshot is being compressed.
     * The public API instead copies synchronously so its caller may reuse
     * the snapshot immediately after create() returns. */
    static RecordingWriter capture(Path directory, SceneSnapshot base) throws IOException {
        return create(directory,base,true);
    }

    private static RecordingWriter create(Path directory, SceneSnapshot base, boolean detached) throws IOException {
        Objects.requireNonNull(base);
        Path target = directory.toAbsolutePath().normalize();
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        Path parent = Files.createDirectories(target.getParent());
        Path staging = Files.createTempDirectory(parent, PREFIX);
        RecordingWriter out = new RecordingWriter(target, staging, base);
        try {
            out.frames = out.open(FRAMES);
            out.frames.writeInt(FrameStream.V2);
            if (detached) {
                out.deltas = new RecordingDeltas(base.sections);
                out.saving = CompletableFuture.runAsync(() -> {
                    try {
                        base.save(staging.resolve(BASE));
                        out.deltas.compactBase();
                    }
                    catch (IOException e) { throw new CompletionException(e); }
                }, Thread.ofPlatform().name("SpectralGI recording base")::start);
            } else base.save(staging.resolve(BASE));
            return out;
        } catch (IOException | RuntimeException failure) {
            try { out.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private RecordingWriter(Path target, Path staging, SceneSnapshot base) {
        this.target = target;
        this.staging = staging;
        width = base.atlasW;
        rows = base.atlasUvRows == 0 ? 0 : base.atlasH - base.atlasUvRows;
        pixels = (long)width * rows;
    }

    private DataOutputStream open(String name) throws IOException {
        var file = Files.newOutputStream(staging.resolve(name), StandardOpenOption.CREATE_NEW);
        try {
            return new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(file, RenderIO.CHUNK)));
        } catch (IOException | RuntimeException failure) {
            try { file.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void awaitBase() throws IOException {
        if (saving == null) return;
        try { saving.join(); }
        catch (CompletionException ex) {
            failed = true;
            if (ex.getCause() instanceof IOException io) throw io;
            throw new IOException("Could not save recording base",ex.getCause());
        } finally { saving = null; }
    }

    private void ready() throws IOException {
        if (saving != null && saving.isDone()) awaitBase();
        if (closed || failed) throw new IOException(closed ? "Recording closed" : "Incomplete recording");
    }

    /** Output a camera and world state. Seconds are nonnegative and
     * nondecreasing. Omitted sections persist. A zero-count section deletes
     * the old mesh at its key. Each quad is a 100-byte native record. */
    public void frame(float seconds, float[] camera, double originX, double originZ, float exposure,
                      List<SceneSnapshot.Section> changes) throws IOException {
        ready();
        if (!(Float.isFinite(seconds) && seconds >= lastFrame)) throw new IOException("Invalid recording time");
        SceneSnapshot.validateFrame(camera, originX, originZ, exposure);
        if (changes.size() > SceneSnapshot.MAX_CHANGES) throw new IOException("Too many section changes");
        for (var s : changes) {
            int n = FrameStream.bytes(s.count());
            if (s.quads() == null || s.quads().limit() < n) throw new IOException("Incomplete recording mesh");
        }
        failed = true;
        if (deltas != null) changes = deltas.filter(changes);
        frames.writeFloat(seconds);
        frames.writeInt(camera.length);
        for (float value : camera) frames.writeFloat(value);
        frames.writeDouble(originX);
        frames.writeDouble(originZ);
        frames.writeFloat(exposure);
        frames.writeInt(changes.size());
        for (var s : changes) SceneSnapshot.writeSection(io, frames, s);
        lastFrame = seconds;
        failed = false;
    }

    /** Output only camera and environment changes, retaining all meshes. */
    public void frame(float seconds, float[] camera, double originX, double originZ, float exposure) throws IOException {
        frame(seconds, camera, originX, originZ, exposure, List.of());
    }

    static void validateTexture(float time, float previous, int x, int y, int w, int h,
                                int width, int rows, long remaining) throws IOException {
        if (x < 0 || y < 0 || w <= 0 || h <= 0 || w > 1024 || h > 1024 ||
                x > width-w || y > rows-h || (long)w*h > remaining ||
                !Float.isFinite(time) || time < previous)
            throw new IOException("Invalid recording texture at " + time);
    }

    /** Append a new RGBA8 entity texture. X,Y are relative to the first
     * reserved entity row, immediately below atlasUvRows. The total patch
     * area must fit the reserve. A base without entity rows accepts none. */
    public void texture(float seconds, int x, int y, int w, int h, byte[] rgba) throws IOException {
        ready();
        validateTexture(seconds, lastTexture, x, y, w, h, width, rows, pixels);
        if (rgba == null || rgba.length != w*h*4) throw new IOException("Invalid texture length");
        failed = true;
        if (textures == null) textures = open(TEXTURES);
        textures.writeFloat(seconds);
        textures.writeInt(x); textures.writeInt(y);
        textures.writeInt(w); textures.writeInt(h);
        textures.write(rgba);
        lastTexture = seconds;
        pixels -= (long)w*h;
        failed = false;
    }

    private void completeStreams() throws IOException {
        // Attempt both closes even if one stream fails during finalisation.
        try (var a = frames; var b = textures) {
            frames = textures = null;
            awaitBase();
        }
    }

    /** Finish both streams and make the directory visible at its final
     * path. Never replace a concurrently created recording. */
    public Path finish() throws IOException {
        ready();
        failed = true;
        completeStreams();
        Files.move(staging, target);
        closed = true;
        return target;
    }

    /** Used by the game on unexpected failures. First try to publish
     * the valid prefix if capture failed before another write began.
     * A partial I/O failure keeps the staging directory for recovery. */
    Path preserve(Throwable failure) {
        if (!failed && !closed) {
            try { return finish(); }
            catch (IOException | RuntimeException ex) { failure.addSuppressed(ex); }
        }
        if (!closed) {
            closed = true;
            try { completeStreams(); }
            catch (IOException | RuntimeException ex) { failure.addSuppressed(ex); }
        }
        return staging;
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        IOException failure = null;
        try { completeStreams(); } catch (IOException ex) { failure = ex; }
        for (String file : List.of(TEXTURES, FRAMES, BASE, "")) {
            try { Files.deleteIfExists(staging.resolve(file)); }
            catch (IOException ex) {
                if (failure == null) failure = ex;
                else failure.addSuppressed(ex);
            }
        }
        if (failure != null) throw failure;
    }
}
