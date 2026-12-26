import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.FrameBlocks;
import dev.spectralgi.api.SpectralExtension.Frame;
import example.BubbleColumns;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Compile the sample with the public mod jar, without game classes. */
public final class BubbleColumnsTest {
    static final class Pool implements FrameBlocks {
        int queries;
        List<Sample> cells = new ArrayList<>();
        @Override public Optional<Sample> at(int x, int y, int z) {
            return cells.stream().filter(s -> x == s.x() && y == s.y() && z == s.z()).findFirst();
        }
        @Override public List<Sample> nearest(String id, int radius, int limit) {
            queries++;
            require(id.equals("minecraft:bubble_column") && radius <= MAX_RADIUS && limit <= MAX_RESULTS);
            return cells.stream().limit(limit).toList();
        }
        void column(int x, boolean down) {
            for (int y=62; y>=58; y--) cells.add(new Sample(x, y, -7, "minecraft:bubble_column",
                    Map.of("drag", Boolean.toString(down)), 0));
        }
    }

    static final int X = 29_999_744;
    static final FogVolume CUSTOM = new FogVolume(1, 61, 3, 1, 1, 1, .7f);
    static final BubbleColumns EXTENSION = new BubbleColumns();
    static final Pool POOL = new Pool();

    static void require(boolean ok) {
        if (!ok) throw new AssertionError("water column callback");
    }

    static List<FogVolume> sample(int tick, int origin, List<FogVolume> custom) {
        var frame = new Frame("minecraft:overworld", tick, .25f, X, 60, -7, origin, -256, 0, 0, true, false);
        var env = Environment.from(new float[32]).bubbles(new BubbleField(.3f, .4f, custom));
        EXTENSION.environment(frame, env, POOL);
        var air = Environment.from(env.snapshot()).bubbles();
        require(air.falls() == .3f && air.wake() == .4f && air.volumes().size() <= FogVolume.LIMIT);
        require(air.volumes().subList(0, custom.size()).equals(custom));
        return air.volumes().subList(custom.size(), air.volumes().size());
    }

    public static void main(String[] args) {
        POOL.column(X + 1, true);
        POOL.column(X - 1, false);
        var existing = List.of(CUSTOM);
        var a = sample(12, X, existing);
        var b = sample(13, X - 256, existing);
        require(a.size() == 20 && b.size() == 20 && POOL.queries == 1);
        for (int i=0; i<a.size(); i++) {
            var p = a.get(i);
            var q = b.get(i);
            boolean up = i < 10;
            require(p.y() >= 58 && p.y() <= 63 && Math.abs(p.x() - (up ? -.5 : 1.5)) < .121);
            require(Math.abs(q.x()-p.x()-256) < .05 && Math.abs(q.z()-p.z()) < .05);
            double dy = q.y()-p.y();
            dy -= Math.rint(dy/5)*5;
            require(Math.abs(dy-(up ? .105 : -.085)) < 1e-5);
        }
        require(sample(12, X, existing).equals(a) && POOL.queries == 2);
        require(sample(13, X, java.util.Collections.nCopies(123, CUSTOM)).isEmpty());
        POOL.cells.clear();
        require(sample(18, X, existing).isEmpty() && POOL.queries == 3);
        System.out.println("PASS game-free extension, both directions, rebasing, seek, cache and capacity");
    }
}
