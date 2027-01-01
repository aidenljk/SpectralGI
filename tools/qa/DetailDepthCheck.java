package dev.spectralgi;

import dev.spectralgi.api.CameraTrack;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/** Compare two Copperleaf captures made with shots-detail-depth.txt and qaDepth.
 * Restrict the colour test to a disagreement between coarse cutout depth and
 * a fully covered, visibly blue-green background in the traced linear frame.
 * The slate check is geometric. It must survive replacing the leaf entirely. */
public final class DetailDepthCheck {
    /** Read the actual poses before inspecting depth. A turn of even two degrees
     * tilts a flat wall enough to fail the one-block check. The capture stores
     * horizontal positions relative to 1024-block floating origins. */
    private static double camera(Path dir, String shot) throws Exception {
        var view = SceneSnapshot.readView(dir.resolve(shot+".sgscene"));
        var key = CameraTrack.Key.fromCamera(0,view.camera(),0,0);
        double x = shot.equals("patina") ? 954.5 : 957.5;
        double z = switch (shot) {
            case "patina" -> 849;
            case "slate" -> 847;
            default -> 847.47;
        };
        double pitch = shot.equals("rim") ? -11 : 0;
        if (Math.abs(Math.IEEEremainder(key.x()-x,1024)) > .001 ||
                Math.abs(key.y()-154.5) > .001 ||
                Math.abs(Math.IEEEremainder(key.z()-z,1024)) > .001 ||
                Math.abs(key.yaw()) > .002 || Math.abs(key.pitch()-pitch) > .002 || Math.abs(key.roll()) > .002)
            throw new AssertionError("Camera moved in "+dir.getFileName()+"/"+shot+" "+key);
        return key.fov();
    }

    private static int count(Path dir, String shot) throws Exception {
        var display = ImageIO.read(dir.resolve(shot+"-rt.png").toFile());
        var linear = ExrWriter.read(dir.resolve(shot+"-linear.exr"),3);
        var depth = ExrWriter.read(dir.resolve(shot+"-depth.exr"),3);
        int w = depth.width(), h = depth.height();
        if (display.getWidth()!=w || display.getHeight()!=h || linear.width()!=w || linear.height()!=h)
            throw new IllegalArgumentException("Capture this shot with matching output sizes");
        boolean solid = shot.equals("slate") || shot.equals("patina");
        int errors=0, candidates=0;
        for (int y=0;y<h;y++) for (int x=0;x<w;x++) {
            int i = 3*(y*w+x);
            float front=depth.pixels()[i], trace=depth.pixels()[i+1], alpha=depth.pixels()[i+2];
            if (!Float.isFinite(front+trace+alpha) || front<0 || trace<0 || alpha<0 || alpha>1)
                throw new AssertionError("Invalid depth or coverage");
            if (solid && Math.abs(x-w/2)<50 && Math.abs(y-h/2)<50
                    && (Math.abs(front-1)>.001 || Math.abs(trace-1)>.001 || alpha<1))
                throw new AssertionError("New solid surface missing at "+x+","+y);
            if (alpha<=.999f || front==0 || (trace!=0 && front>=trace*.998f-.02f)) continue;
            float g=linear.pixels()[i+1], b=linear.pixels()[i+2];
            if (!(g<1.2f*b && b>.03f)) continue;
            ++candidates;
            int pixel=display.getRGB(x,h-1-y);
            int red=pixel>>16&255, green=pixel>>8&255, blue=pixel&255;
            if (green>1.26f*blue && green>1.14f*red) ++errors;
        }
        if (!solid && candidates<16) throw new AssertionError("No useful depth disagreements for "+shot);
        System.out.printf("%s %s %d eligible, %d residual green pixels%n",dir.getFileName(),shot,candidates,errors);
        return errors;
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=2) throw new IllegalArgumentException("detailDepth-off-directory detailDepth-on-directory");
        var shots = new String[]{"frond","rim","patina","slate"};
        for (var shot : shots)
            if (Math.abs(camera(Path.of(args[0]),shot)-camera(Path.of(args[1]),shot)) > .002)
                throw new AssertionError("Changed field of view for "+shot);
        for (var shot : shots) {
            int before=count(Path.of(args[0]),shot), after=count(Path.of(args[1]),shot);
            // The jitter and weather are sampled in separate game sessions.
            if (shot.equals("frond") || shot.equals("rim")) {
                if (before<16 || after*20>before)
                    throw new AssertionError(shot+" expected at least a 95% reduction from a visible error");
            } else if (after!=0) throw new AssertionError("Opaque colour mismatch");
        }
        System.out.println("PASS promoted cutouts, sky openings and opaque replacement");
    }
}
