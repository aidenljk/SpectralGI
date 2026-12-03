import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
public final class LeafFaces {
    public static void main(String[] a) throws Exception {
        Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object s = load.invoke(null, Path.of(a[0]));
        int shown = 0, onGrid = 0, off = 0;
        for (Object sec : (List<?>) sc.getField("sections").get(s)) {
            Class<?> rc = sec.getClass();
            int n = (int) rc.getMethod("count").invoke(sec);
            ByteBuffer q = ((ByteBuffer) rc.getMethod("quads").invoke(sec)).duplicate().order(ByteOrder.nativeOrder());
            for (int i = 0; i < n; ++i) {
                if ((q.getInt(i * 100 + 96) & 0x1ff) != 0x104) continue;
                float[][] v = new float[4][3];
                for (int k = 0; k < 4; ++k) for (int c = 0; c < 3; ++c) v[k][c] = q.getFloat(i * 100 + k * 24 + c * 4);
                int axis = -1;
                for (int c = 0; c < 3; ++c) if (v[0][c] == v[1][c] && v[1][c] == v[2][c]) axis = c;
                if (axis >= 0 && Math.abs(v[0][axis] - Math.round(v[0][axis])) < 1e-3) ++onGrid; else ++off;
                if (shown < 4) { ++shown; System.out.printf("quad: %s %s %s %s%n", java.util.Arrays.toString(v[0]), java.util.Arrays.toString(v[1]), java.util.Arrays.toString(v[2]), java.util.Arrays.toString(v[3])); }
            }
        }
        System.out.printf("leaf quads on grid %d, off grid %d%n", onGrid, off);
    }
}