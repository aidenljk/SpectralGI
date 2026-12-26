package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FrameBlocks;
import dev.spectralgi.api.SpectralExtension;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Random;

/** Compare section pruning with a full stable sort in world coordinates. */
public final class FrameBlocksTest {
    private record Point(int x, int y, int z) {
        long square(int a) { return (long)a*a; }
        long distance(Point p) { return square(x-p.x) + square(y-p.y) + square(z-p.z); }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void search(Point eye, int radius, int capacity) {
        var bounded = new BlockSearch(eye.x, eye.y, eye.z, radius, capacity);
        var all = new BlockSearch(eye.x, eye.y, eye.z, radius, capacity);
        var expected = new ArrayList<Point>();
        Random r = new Random(173);
        for (int cx = -5; cx <= 5; cx++) for (int cz = -5; cz <= 5; cz++) for (int cy = -5; cy <= 5; cy++) {
            int x = (eye.x & ~15) + 16*cx, y = (eye.y & ~15) + 16*cy, z = (eye.z & ~15) + 16*cz;
            boolean section = all.intersects(x, y, z);
            boolean nearest = bounded.intersects(x, y, z, true);
            for (int i = 0; i < 32; ++i) {
                var p = new Point(x + r.nextInt(16), y + r.nextInt(16), z + r.nextInt(16));
                if (eye.distance(p) <= (long)radius*radius) expected.add(p);
                if (section) all.visit(p.x, p.y, p.z);
                if (nearest) bounded.visit(p.x, p.y, p.z);
            }
        }
        require(all.count() == expected.size(), "wrong total");
        expected.sort(Comparator.comparingLong(eye::distance));
        var positions = new ArrayList<Point>();
        bounded.forEach((x, y, z) -> positions.add(new Point(x, y, z)));
        require(positions.equals(expected.subList(0, Math.min(capacity, expected.size()))), "unstable order or bad pruning");
        require(bounded.positions().equals(all.positions()), "different scout and extension results");
    }

    private static void compatibility() {
        var data = new HashMap<String,String>();
        data.put("drag", "false");
        var sample = new FrameBlocks.Sample(-1, 62, 4, "minecraft:bubble_column", data, 0);
        data.clear();
        require("false".equals(sample.properties().get("drag")), "state alias");
        try {
            sample.properties().clear();
            throw new AssertionError("writable state");
        } catch (UnsupportedOperationException expected) {}
        var frame = new SpectralExtension.Frame("minecraft:overworld", 400, 0, -.7, 62, 4, -256, 0, 0, 0, true, false);
        var view = new FrameBlocks() {
            @Override public Optional<Sample> at(int x, int y, int z) {
                return x == -1 && y == 62 && z == 4 ? Optional.of(sample) : Optional.empty();
            }
            @Override public List<Sample> nearest(String id, int radius, int limit) {
                return sample.id().equals(id) ? List.of(sample) : List.of();
            }
        };
        var env = Environment.from(new float[32]);
        var old = new SpectralExtension() {
            @Override public void environment(Frame f, Environment e) {
                e.bubbles(new dev.spectralgi.api.BubbleField(.5f, .25f));
            }
        };
        old.environment(frame, env, view);
        require(env.bubbles().wake() == .25f && env.bubbles().falls() == .5f, "older provider skipped");
    }

    public static void main(String[] args) {
        for (var eye : List.of(new Point(-1, 62, 15), new Point(29_999_888, -32, -29_999_887))) {
            for (int radius : new int[]{0, 1, 16, 24, FrameBlocks.MAX_RADIUS}) {
                for (int n : new int[]{1, 16, 64, FrameBlocks.MAX_RESULTS}) search(eye, radius, n);
            }
        }
        compatibility();
        System.out.println("PASS nearest block selection, stable order, immutable properties and legacy callbacks");
    }
}
