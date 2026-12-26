import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;

/** Verify the studio in shots-subsurface.txt; optionally write a matched local-only control. */
public final class SurfaceCaptureTest {
    public static void main(String[] args) throws Exception {
        SceneSnapshot scene=SceneSnapshot.load(Path.of(args[0]));
        int[] count=new int[8];
        for(var section:scene.sections) {
            var buffer=section.quads().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            for(int i=0;i<section.count();++i) {
                int m=buffer.getInt(100*i+96);
                if((m&255)!=9) continue;
                int profile=m>>>8 & 255;
                if(profile==0||profile>=count.length) throw new AssertionError("Unknown profile "+profile);
                count[profile]++;
            }
        }
        System.out.println("Diffusion faces "+Arrays.toString(count));
        if(count[1]<20||count[4]<20||count[5]<20)
            throw new AssertionError("Studio material did not reach the snapshot");
        if(args.length==2) {
            scene.camera=Environment.from(scene.camera).subsurface(0).snapshot();
            scene.save(Path.of(args[1]));
        }
        System.out.println("PASS captured material words");
    }
}
