package dev.spectralgi;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public final class RecordingDeltasTest {
    private static SceneSnapshot.Section entry(int x, int y, int i) {
        var b = ByteBuffer.allocateDirect(128);
        if (i >= 0) b.put(i, (byte)1);
        b.position(81);
        return new SceneSnapshot.Section(x, y, -808, 1, b);
    }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    public static void main(String[] args) {
        var untouched = entry(42, -3, -1);
        var filler = new ArrayList<SceneSnapshot.Section>();
        for (int i = 0; i < 10000; ++i) filler.add(entry(i, -3, -1));
        var state = new RecordingDeltas(filler);
        var duplicate = entry(42, -3, 100); // trailing capacity is not serialized
        var first = entry(42, -3, 0);
        var uv = entry(42, -3, 12);
        var last = entry(42, -3, 99);
        var entity = entry(0, SceneSnapshot.ENTITY_KEY_Y, 60);
        var delete = new SceneSnapshot.Section(42, -3, -808, 0, ByteBuffer.allocate(0));
        check(state.filter(List.of(duplicate, untouched)).isEmpty());
        var saved = CompletableFuture.runAsync(state::compactBase);
        check(state.filter(List.of(duplicate, first, first, uv, uv, last, last)).equals(List.of(first, uv, last)));
        for (int i = 0; i < 10000; ++i) {
            if (i == 42) continue;
            check(state.filter(List.of(filler.get(i))).isEmpty());
        }
        saved.join();
        check(state.filter(List.of(last)).isEmpty());
        check(state.filter(List.of(entity, last, entity, last, delete, delete, last, last, untouched))
                .equals(List.of(entity, entity, delete, last, untouched)));
        check(state.filter(List.of(duplicate)).isEmpty());
        var moved = entry(42, -2, -1);
        check(state.filter(List.of(moved, moved, untouched)).equals(List.of(moved)));
        check(untouched.quads().position() == 81 && first.quads().position() == 81);
        System.out.println("PASS recording terrain before/during/after compaction, edits, deletion and reinsertion");
    }
}
