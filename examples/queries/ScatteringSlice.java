import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.PackFile;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** Measure one angular slice of a captured BSDF or phase function. SpectralGI 0.5.0 and Java 21. */
public final class ScatteringSlice {
    public static void main(String[] args) throws Exception {
        if (args.length != 4 && args.length != 5)
            throw new IllegalArgumentException("Expected scene.sgscene u v wavelength_nm [material.sgi]");
        float u = Float.parseFloat(args[1]), v = Float.parseFloat(args[2]), nm = Float.parseFloat(args[3]);
        if (!(u >= 0 && u <= 1 && v >= 0 && v <= 1 && nm >= 360 && nm <= 830))
            throw new IllegalArgumentException("Use normalized film coordinates and 360–830 nm");
        SceneSnapshot snapshot = SceneSnapshot.load(Path.of(args[0]));
        if (args.length == 5) {
            var pack = GraphicsProgram.compile(PackFile.join(List.of(Path.of(args[4]))));
            snapshot.camera = GraphicsProgram.embedded(snapshot.camera).overlay(pack).apply(snapshot.camera);
        }
        try (var scene = RayScene.open(snapshot)) {
            measure(scene, u, v, nm);
        }
    }

    static void measure(RayScene scene, float u, float v, float nm) {
        var first = new RayBatch(1);
        scene.primary(first, scene.direction(u, v), nm, 147, RayBatch.SOLAR);
        scene.trace(first);
        var hit = first.get(0);
        if (hit.event() != RayBatch.Event.SURFACE && hit.event() != RayBatch.Event.VOLUME) {
            System.err.println("First event is " + hit.event() + ". Aim at a diffuse surface or scattering volume.");
            return;
        }

        // Zero degrees points along the shading normal, or forward in a medium.
        Vec3 n = (hit.event() == RayBatch.Event.SURFACE ? hit.shadingNormal() : hit.incoming()).unit();
        Vec3 t = (Math.abs(n.y()) < .95f ? new Vec3(-n.z(), 0, n.x()) : new Vec3(n.y(), -n.x(), 0)).unit();
        System.err.printf(Locale.ROOT, "%s at %.5f blocks, %.3f nm, tag %d, spatial %b%n",
                hit.event(), hit.distance(), hit.nm(), hit.tag(), hit.spatial());

        // One submission for the whole curve. Every direction sees the same
        // free flight, thin filters and sampled subsurface exit.
        var slice = new RayBatch(181);
        for (int angle = 0; angle <= 180; angle++) {
            float a = (float)Math.cos(Math.toRadians(angle)), b = (float)Math.sin(Math.toRadians(angle));
            slice.evaluate(hit, new Vec3(n.x()*a+t.x()*b, n.y()*a+t.y()*b, n.z()*a+t.z()*b));
        }
        scene.trace(slice);
        System.out.println("degrees,scatter,proposal_pdf,reverse_pdf");
        for (int i = 0; i < slice.size(); i++) {
            var row = slice.get(i);
            System.out.printf(Locale.ROOT, "%d,%.9g,%.9g,%.9g%n",
                    i, row.scatter(), row.pdf(), row.reversePdf());
        }
    }
}
