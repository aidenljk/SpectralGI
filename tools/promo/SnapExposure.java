import java.lang.reflect.*;
import java.nio.file.Path;
public final class SnapExposure {
    public static void main(String[] a) throws Exception {
        Class<?> ss = Class.forName("dev.spectralgi.SceneSnapshot");
        Method load = ss.getDeclaredMethod("load", Path.class); load.setAccessible(true);
        for (String f : a) { Object s = load.invoke(null, Path.of(f)); Field e = ss.getDeclaredField("exposure"); e.setAccessible(true); System.out.println(Path.of(f).getFileName() + " exposure " + e.get(s)); }
    }
}