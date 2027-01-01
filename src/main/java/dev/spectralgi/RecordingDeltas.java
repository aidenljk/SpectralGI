package dev.spectralgi;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/**
 * Suppress unchanged terrain in game recordings. Minecraft can rebuild both sides
 * of a section edge even when only one block changed. Compare the final records,
 * after tint, emitter media, contacts, model grouping and fixed-atlas UVs.
 *
 * Capture owns immutable base buffers. Borrow them while the writer is active,
 * then keep only a 32-byte fingerprint per section. No base scan on the render
 * thread, no second geometry cache and no references to live ChunkData.
 */
final class RecordingDeltas {
    private record Cell(int x, int y, int z) {
        Cell(SceneSnapshot.Section s) { this(s.x(), s.y(), s.z()); }
    }

    private static final class Saved {
        private volatile ByteBuffer source;
        private byte[] fingerprint;

        Saved(ByteBuffer bytes) { source = bytes; }
        Saved(byte[] bytes) { fingerprint = bytes; }

        // The base writer is the sole mutator. Publish the hash before
        // releasing the view. A reader that already took a view can finish.
        void compact(MessageDigest digest) {
            fingerprint = hash(digest, source);
            source = null;
        }
    }

    private final HashMap<Cell, Saved> terrain = new HashMap<>();
    private final MessageDigest digest = sha256();
    private Saved[] originals;

    RecordingDeltas(List<SceneSnapshot.Section> base) {
        for (var s : base)
            if (!FrameStream.entityKey(s.y()) && s.count() > 0)
                terrain.put(new Cell(s), new Saved(view(s)));
        originals = terrain.values().toArray(Saved[]::new);
    }

    private static ByteBuffer view(SceneSnapshot.Section s) {
        return s.quads().slice(0, Math.multiplyExact(s.count(), TerrainCodec.QUAD_BYTES));
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static byte[] hash(MessageDigest d, ByteBuffer bytes) {
        d.update(bytes.duplicate());
        return d.digest();
    }

    // Worker only. Do not touch the map the render thread keeps updating.
    void compactBase() {
        MessageDigest worker = sha256();
        for (var section : originals) section.compact(worker);
        originals = null;
    }

    // Render thread only. Preserve order, including delete/reinsert in one frame.
    private boolean accept(SceneSnapshot.Section s) {
        if (FrameStream.entityKey(s.y())) return true;
        Cell key = new Cell(s);
        if (s.count() == 0) return terrain.remove(key) != null;
        ByteBuffer bytes = view(s);
        Saved old = terrain.get(key);
        ByteBuffer source = old == null ? null : old.source;
        if (source != null && source.equals(bytes)) return false;
        byte[] stamp = hash(digest, bytes);
        if (source == null && old != null && Arrays.equals(stamp, old.fingerprint)) return false;
        terrain.put(key, new Saved(stamp));
        return true;
    }

    List<SceneSnapshot.Section> filter(List<SceneSnapshot.Section> changes) {
        if (changes.isEmpty()) return changes;
        ArrayList<SceneSnapshot.Section> kept = null;
        int i = 0;
        for (var s : changes) {
            if (accept(s)) {
                if (kept != null) kept.add(s);
            } else if (kept == null) kept = new ArrayList<>(changes.subList(0, i));
            ++i;
        }
        return kept == null ? changes : kept;
    }
}
