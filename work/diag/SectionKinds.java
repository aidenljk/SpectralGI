import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.*;
public final class SectionKinds {
    public static void main(String[] a) throws Exception {
        Class<?> sc = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = sc.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        Object s = load.invoke(null, Path.of(a[0]));
        int minY = Integer.parseInt(a[1]);
        for (Object sec : (List<?>) sc.getField("sections").get(s)) {
            Class<?> rc = sec.getClass();
            int x = (int) rc.getMethod("x").invoke(sec), y = (int) rc.getMethod("y").invoke(sec), z = (int) rc.getMethod("z").invoke(sec);
            if (y < minY) continue;
            int n = (int) rc.getMethod("count").invoke(sec);
            ByteBuffer q = ((ByteBuffer) rc.getMethod("quads").invoke(sec)).duplicate().order(ByteOrder.nativeOrder());
            Map<Integer,Integer> m = new TreeMap<>();
            for (int i = 0; i < n; ++i) m.merge(q.getInt(i * 100 + 96) & 0x1ff, 1, Integer::sum);
            System.out.printf("section %d %d %d: %s%n", x, y, z, m);
        }
    }
}