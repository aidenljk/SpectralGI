import dev.spectralgi.SceneSnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Dim one practical on set. Change its emitted radiance before tracing so the
 * stone below the lamp, the foliage above it and the water all see the edit.
 * The original mask, contact medium, lamp colour and other lights stay intact.
 */
public final class LampStudy {
    // Garden coordinates (-3,2,4) in garden.py. Scene section coordinates are absolute.
    private static final int X=956, Y=156, Z=833;
    private static final int STRIDE=100, MATERIAL=96;
    private static final int SCALE=255 << 8;

    private static boolean inside(ByteBuffer data, int p, int axis, int local) {
        int a = p + 4*axis;
        double center = .25 * ((double)data.getFloat(a) + data.getFloat(a+24)
                + data.getFloat(a+48) + data.getFloat(a+72));
        return center >= local && center < local+1;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("source.sgscene newFolder stopsDown ...");
        var scene = SceneSnapshot.load(Path.of(args[0]));
        var section = scene.sections.stream()
                .filter(s -> s.x()==(X>>4) && s.y()==(Y>>4) && s.z()==(Z>>4))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Camera capture missed the bank"));
        ByteBuffer data = section.quads().duplicate().order(ByteOrder.nativeOrder());
        var edits = new java.util.ArrayList<Integer>();
        for (int i=0; i<section.count(); ++i) {
            int p=i*STRIDE, material=data.getInt(p+MATERIAL);
            if ((material & 255) != 5 || !inside(data,p,0,X&15)
                    || !inside(data,p,1,Y&15) || !inside(data,p,2,Z&15)) continue;
            if ((material & SCALE) != 56<<8 || (material & (1<<16)) == 0)
                throw new IllegalArgumentException("Expected the original masked 14-unit garden lantern");
            edits.add(p+MATERIAL);
        }
        if (edits.isEmpty()) throw new IllegalArgumentException("No bank lantern in this capture");
        var output = Files.createDirectory(Path.of(args[1]));
        for (int i=2;i<args.length;++i) {
            int stops = Integer.parseInt(args[i]);
            if (stops<0 || stops>5) throw new IllegalArgumentException("Choose 0 to 5 stops");
            Path file = output.resolve("lamp"+stops+".sgscene");
            if (Files.exists(file)) throw new IllegalArgumentException("Repeated stop "+stops);
            // The byte stores quarter units. Compute from the original on every trial.
            int level = Math.round(56.f/(1<<stops));
            for (int p : edits) data.putInt(p, (data.getInt(p) & ~SCALE) | (level<<8));
            scene.save(file);
            System.out.printf(Locale.ROOT,"%s  %d faces  emission %.2f%n",file,edits.size(),level*.25f);
        }
    }
}
