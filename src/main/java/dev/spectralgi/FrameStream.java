package dev.spectralgi;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/**
 * Sequential decoder for recorded section replacements. A validating pass
 * discovers duration without materialising meshes. Playback retains only the
 * current view and a bounded group of pending uploads, independent of shot length.
 */
final class FrameStream implements AutoCloseable {
    static final int V2 = 0xffc05347; // negative quiet NaN, never a legacy time
    private static final int ARENA = 8 << 20;
    record Summary(int frames, float duration, String views, int weather) {}
    record View(float[] camera, double originX, double originZ, float exposure) {}
    private record Key(int x, int y, int z) {}

    private final DataInputStream in;
    private final SceneEdits.CameraEdit edit;
    private final boolean extended;
    private final RenderIO io = new RenderIO();
    private final LinkedHashMap<Key, SceneSnapshot.Section> pending = new LinkedHashMap<>();
    private ByteBuffer arena;
    private float current = Float.NEGATIVE_INFINITY, next;
    private Preview preview;
    record Preview(float time, View view, SceneSnapshot.Section entity) {}
    private View view;

    FrameStream(Path dir, SceneEdits.CameraEdit edit) throws IOException {
        this.edit = edit;
        Path file = dir.resolve("frames.bin.gz");
        boolean missing = Files.notExists(file);
        InputStream raw = missing ? InputStream.nullInputStream() : Files.newInputStream(file);
        try {
            InputStream data = missing ? raw : new GZIPInputStream(raw, RenderIO.CHUNK);
            in = new DataInputStream(new BufferedInputStream(data, RenderIO.CHUNK));
            in.mark(4);
            boolean empty = in.read() < 0;
            in.reset();
            extended = !empty && in.readInt() == V2;
            if (!extended) in.reset();
            next = time(0);
        } catch (IOException | RuntimeException failure) {
            raw.close();
            throw failure;
        }
    }

    /** Include the effective program on every recorded frame in the resume identity. */
    static Summary inspect(Path dir, SceneEdits.CameraEdit edit) throws IOException {
        MessageDigest digest = SceneSnapshot.digest();
        ByteBuffer bits = ByteBuffer.allocate(4 + 4 * SceneSnapshot.MAX_CAMERA);
        try (var input = new FrameStream(dir, edit)) {
            int count = 0, weather = 0;
            float last = 0;
            while (Float.isFinite(input.next)) {
                last = input.next;
                input.read(null);
                float[] camera = input.view.camera();
                weather |= WeatherLayer.features(camera);
                bits.clear().putInt(camera.length);
                for (float value : camera) bits.putFloat(value);
                digest.update(bits.flip());
                count++;
            }
            return new Summary(count, last, HexFormat.of().formatHex(digest.digest()), weather);
        }
    }

    private float time(float previous) throws IOException {
        in.mark(1);
        if (in.read() == -1) return Float.POSITIVE_INFINITY;
        in.reset();
        float t = in.readFloat();
        if (!Float.isFinite(t) || t < previous) throw new IOException("Invalid recording time " + t);
        return t;
    }

    private View readView() throws IOException {
        float[] camera = new float[extended ? SceneSnapshot.cameraSize(in.readInt()) : SceneSnapshot.BASE_CAMERA];
        for (int i = 0; i < camera.length; ++i) camera[i] = in.readFloat();
        double x = in.readDouble(), z = in.readDouble();
        float exposure = in.readFloat();
        SceneSnapshot.validateFrame(camera, x, z, exposure);
        return new View(edit.apply(camera, x, z), x, z, exposure);
    }

    private void read(Consumer<SceneSnapshot.Section> sink) throws IOException {
        current = next;
        preview = null;
        view = readView();
        int count = SceneSnapshot.sectionCount(in);
        for (int i = 0; i < count; ++i) {
            int sx = in.readInt(), sy = in.readInt(), sz = in.readInt(), quads = in.readInt();
            int bytes = bytes(quads);
            if (in.readInt() != bytes)
                throw new IOException("Invalid recording section");
            if (sink == null) {
                in.skipNBytes(bytes);
                continue;
            }
            // A section can change at game frame rate, much faster than output.
            // Only the latest version in this group has to reach the renderer.
            if (arena == null) arena = buffer(bytes);
            if (bytes > arena.remaining()) {
                flush(sink);
                if (bytes > arena.capacity()) arena = buffer(bytes);
            }
            ByteBuffer data = arena.slice(arena.position(), bytes).order(ByteOrder.nativeOrder());
            io.readInto(in, data);
            arena.position(arena.position() + bytes);
            pending.put(new Key(sx, sy, sz), new SceneSnapshot.Section(sx, sy, sz, quads, data));
            if (pending.size() >= 4096) flush(sink);
        }
        next = time(next);
    }

    static int bytes(int quads) throws IOException {
        if (quads > (1 << 20)) throw new IOException("Oversized recording mesh");
        return RenderIO.quadBytes(quads);
    }

    private static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(Math.max(ARENA, bytes)).order(ByteOrder.nativeOrder());
    }

    /** The sink must finish reading the direct buffer before returning. */
    View advance(float seconds, Consumer<SceneSnapshot.Section> sink) throws IOException {
        return advanceTo(seconds + 1e-4f, sink);
    }

    View advanceTo(float seconds, Consumer<SceneSnapshot.Section> sink) throws IOException {
        if (!Float.isFinite(seconds) || seconds < current || sink == null)
            throw new IllegalArgumentException("Invalid replay request");
        while (next <= seconds) read(sink);
        flush(sink);
        return view;
    }

    float currentTime() { return current; }
    View currentView() { return view; }

    // Peek inside the buffered, uncompressed stream. Never apply a future
    // section or retain terrain across frames. Oversized updates keep the
    // current model until their timestamp, even when the camera moves.
    Preview preview() throws IOException {
        if (!Float.isFinite(next)) return null;
        if (preview != null) return preview;
        in.mark(ARENA + 4 * SceneSnapshot.MAX_CAMERA + 64);
        try {
            View future = readView();
            int count = SceneSnapshot.sectionCount(in), remaining = ARENA;
            SceneSnapshot.Section entity = null;
            for (int i = 0; i < count; i++) {
                if (remaining < 20) { entity = null; break; }
                int x = in.readInt(), y = in.readInt(), z = in.readInt(), n = in.readInt();
                int size = bytes(n);
                if (in.readInt() != size) throw new IOException("Invalid recording section");
                remaining -= size + 20;
                if (remaining < 0) { entity = null; break; }
                if (!entityKey(y)) { in.skipNBytes(size); continue; }
                if (size == 0) {
                    if (entity != null && entity.x() == x && entity.y() == y && entity.z() == z) entity = null;
                    continue;
                }
                ByteBuffer b = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder());
                io.readInto(in,b);
                entity = new SceneSnapshot.Section(x,y,z,n,b);
            }
            return preview = new Preview(next, future, entity);
        } finally { in.reset(); }
    }

    static boolean entityKey(int y) {
        return y >= SceneSnapshot.ENTITY_KEY_Y / 2 && y < 3 * SceneSnapshot.ENTITY_KEY_Y / 2;
    }

    private void flush(Consumer<SceneSnapshot.Section> sink) {
        pending.values().forEach(sink);
        pending.clear();
        if (arena != null) arena.clear();
    }

    @Override public void close() throws IOException { in.close(); }
}
