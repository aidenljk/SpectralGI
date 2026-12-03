import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Material words of a snapshot's quads: count per (material & 0x1ff). java -cp <jar> QuadKinds.java <scene> */
public final class QuadKinds {
    public static void main(String[] a) throws Exception {
        Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object s = load.invoke(null, Path.of(a[0]));
        Map<Integer, Integer> count = new TreeMap<>();
        for (Object sec : (List<?>) sc.getField("sections").get(s)) {
            Class<?> rc = sec.getClass();
            int n = (int) rc.getMethod("count").invoke(sec);
            ByteBuffer q = ((ByteBuffer) rc.getMethod("quads").invoke(sec)).duplicate().order(ByteOrder.nativeOrder());
            for (int i = 0; i < n; ++i) count.merge(q.getInt(i * 100 + 96) & 0x1ff, 1, Integer::sum);
        }
        count.forEach((k, v) -> System.out.printf("material&0x1ff 0x%03x: %d quads%n", k, v));
    }
}
