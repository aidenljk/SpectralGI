import dev.spectralgi.SceneSnapshot;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;

/** Inspect two QA lake captures with the detailed radius smaller than the live radius.
 * The first one must contain a continuous ring directly outside the detailed mesh. */
public final class PhotoHorizonTest {
    private record Column(int x, int z) {}
    private static final class Span {
        int floor = Integer.MAX_VALUE, ceiling = Integer.MIN_VALUE;
        void add(int y) {
            floor = Math.min(floor, 16*y);
            ceiling = Math.max(ceiling, 16*y + 16);
        }
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static int inspect(String path, int radius, boolean ring) throws Exception {
        SceneSnapshot s = SceneSnapshot.load(Path.of(path));
        int cx = (int)Math.floor((s.camera[0] + s.originX) / 16.), cz = (int)Math.floor((s.camera[2] + s.originZ) / 16.);
        var detailed = new HashMap<Column, Span>();
        var horizon = new HashSet<Column>();
        for (var q : s.sections) {
            if (Math.abs(q.y()) > 128 || q.count() == 0) continue;
            var c = new Column(q.x(), q.z());
            check(Math.max(Math.abs(c.x - cx), Math.abs(c.z - cz)) <= radius, "exact section beyond capture radius");
            detailed.computeIfAbsent(c, k -> new Span()).add(q.y());
        }
        int faces = 0;
        for (var q : s.sections) {
            if (q.y() != SceneSnapshot.HORIZON_KEY_Y) continue;
            var c = new Column(q.x(), q.z());
            check(horizon.add(c), "duplicate tile");
            faces += q.count();
            Span span = detailed.get(c);
            if (span == null) continue;
            var data = q.quads().duplicate().order(ByteOrder.nativeOrder());
            for (int i = 0; i < q.count(); ++i) {
                int off = 100*i;
                float y0 = data.getFloat(off+4), y1 = data.getFloat(off+52);
                if (y0 == y1) {
                    boolean up = data.getFloat(off+32) > data.getFloat(off+8);
                    int block = up ? (int)Math.ceil(y0) - 1 : (int)Math.floor(y0);
                    check(block < span.floor || block >= span.ceiling, "horizontal face overlaps detail");
                } else check(y1 <= span.floor || y0 >= span.ceiling, "wall overlaps detail");
            }
        }
        int gap = 0;
        if (ring) {
            int r = radius + 1;
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++)
                if (Math.max(Math.abs(dx), Math.abs(dz)) == r && !horizon.contains(new Column(cx+dx, cz+dz))) gap++;
        }
        System.out.printf("%s detailed %d proxies %d faces %d missing %d%n",
                path, detailed.size(), horizon.size(), faces, gap);
        if (ring) check(detailed.size() == (2*radius+1)*(2*radius+1), "incomplete detailed square");
        check(gap == 0 && faces <= 550000, "invalid ring or exceeded default budget");
        return horizon.size();
    }
    public static void main(String[] args) throws Exception {
        int radius = Integer.getInteger("radius", 5);
        check(args.length > 0, "pass lake.sgscene first, then any other captures");
        for (int i = 0; i < args.length; i++)
            check(inspect(args[i], radius, i == 0) > 0, "enable captureHorizon");
        System.out.println("PASS");
    }
}
