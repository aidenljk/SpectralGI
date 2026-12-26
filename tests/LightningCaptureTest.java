import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import java.nio.file.Path;
import java.util.Locale;

/** Inspect shots-lightning.txt, then optionally save controls with the exact
 *  same rain, lens, exposure, sky flash and entities as the luminous frame. */
public final class LightningCaptureTest {
    private static void check(Path dir,Path controls,String name,double x,double z) throws Exception {
        var scene=SceneSnapshot.load(dir.resolve(name+".sgscene"));
        float[] c=scene.camera;
        if(c.length<128) throw new AssertionError("legacy camera "+name);
        double wx=scene.originX+c[57],wz=scene.originZ+c[59];
        System.out.printf(Locale.ROOT,"%s flash %.1f power %.0f seed %.0f at %.3f %.3f %.3f top %.2f%n",
                name,c[34],c[61],c[62],wx,c[58],wz,c[60]);
        if(x==0) {
            if(c[34]!=0 || c[61]!=0) throw new AssertionError("persistent strike "+name);
        } else {
            if(c[34]!=1 || c[61]!=1600 || Math.abs(wx-x)>.01 || Math.abs(wz-z)>.01 || c[60]<c[58]+47)
                throw new AssertionError("missing or misplaced lightning "+name);
            if(controls!=null) {
                scene.camera=Environment.from(c).clearLightning().snapshot();
                if(scene.camera[34]!=1 || scene.camera[61]!=0) throw new AssertionError("flash coupling");
                scene.save(controls.resolve(name+"-sky.sgscene"));
            }
        }
    }
    public static void main(String[] args) throws Exception {
        Path dir=Path.of(args[0]),controls=args.length>1?Path.of(args[1]):null;
        check(dir,controls,"before",0,0);
        check(dir,controls,"strike",1074.5,826.5);
        check(dir,controls,"after",0,0);
        check(dir,controls,"far",1124.5,848.5);
        System.out.println("PASS captured discharge timing, position and cleanup");
    }
}
