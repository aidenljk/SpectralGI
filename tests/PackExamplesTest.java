import dev.spectralgi.api.GraphicsProgram;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** Load every distributed pack, without Minecraft or a native renderer. */
public final class PackExamplesTest {
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args.length==0?"examples/packs":args[0]);
        int count=0;
        try(var paths=Files.list(root)) {
            for(Path path:paths.sorted().toList()) {
                if(!path.getFileName().toString().endsWith(".sgi")) continue;
                var pack=GraphicsProgram.compile(Files.readString(path));
                float[] camera=pack.apply(new float[32]);
                if(pack.isEmpty() || !Arrays.equals(camera,GraphicsProgram.embedded(camera).apply(camera)))
                    throw new AssertionError(path);
                System.out.printf(Locale.ROOT,"%s %s%n",path.getFileName(),pack.stages());
                count++;
            }
        }
        if(count==0) throw new AssertionError("no packs found");
        System.out.println("PASS "+count+" example programs");
    }
}
