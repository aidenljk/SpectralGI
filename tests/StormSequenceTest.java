import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Locale;
import javax.imageio.ImageIO;

/** First-frame lightning exposure and history on a captured scene. The
 *  lens is otherwise frozen, including the position of every rain drop.
 *  Use shots-lightning.txt with -Full first. -Dclassic=true skips DLSS. */
public final class StormSequenceTest {
    static final int W=1280,H=720;
    static final int flags=Integer.getInteger("flags",911);
    static int[] render;
    static final ByteBuffer rgba=ByteBuffer.allocateDirect(4*W*H).order(ByteOrder.nativeOrder());
    private record Meter(double mean,double white,double exposure) {}
    private static Meter frame(float[] camera,int n,String name) throws Exception {
        for(int i=0;i<n;i++) NativeBridge.render(0,render[0],render[1],camera,flags,12,320);
        double gain=NativeBridge.exposure();
        if(!(gain>0 && Double.isFinite(gain))) throw new AssertionError("bad exposure");
        rgba.clear();
        NativeBridge.readback(rgba);
        var image=new BufferedImage(W,H,BufferedImage.TYPE_INT_RGB);
        double sum=0;
        int white=0;
        for(int y=0;y<H;y++) for(int x=0;x<W;x++) {
            int p=rgba.getInt(),r=p&255,g=p>>>8&255,b=p>>>16&255;
            if(r>=240 && g>=240 && b>=240) white++;
            sum+=.2126*r+.7152*g+.0722*b;
            image.setRGB(x,H-1-y,r<<16|g<<8|b);
        }
        if(!ImageIO.write(image,"png",Path.of(name+".png").toFile())) throw new AssertionError("PNG");
        double m=sum/(255.*W*H),w=(double)white/(W*H);
        System.out.printf(Locale.ROOT,"%s mean %.4f white %.4f gain %.6f%n",name,m,w,gain);
        return new Meter(m,w,gain);
    }
    public static void main(String[] args) throws Exception {
        var scene=SceneSnapshot.load(Path.of(args[0]));
        String take=Path.of(args[0]).getFileName().toString().replace(".sgscene","");
        float[] on=scene.camera.clone();
        if(!(on.length>=128 && on[61]>0)) throw new AssertionError("Expected a lightning frame");
        on[13]=(float)W/H;
        on[27]=0;
        float[] off=Environment.from(on).clearLightning().weather(on[35],on[33],0,on[39]).snapshot();
        NativeBridge.load();
        try {
            scene.uploadRealtime();
            boolean classic=Boolean.getBoolean("classic");
            render=classic?new int[]{W,H}:NativeBridge.dlss(W,H,2);
            if(render==null) throw new IllegalStateException(NativeBridge.dlssStatus());
            NativeBridge.look(.35f,.7f);
            var dark=frame(off,180,take+"-base");
            var first=frame(on,1,take+"-first");
            var held=frame(on,7,take+"-held");
            var recovery=frame(off,1,take+"-recovery");
            var after=frame(off,60,take+"-settled");
            if(args.length>1) {
                scene.exposure=(float)held.exposure;
                scene.save(Path.of(args[1]));
            }
            on[27]=.142f;
            var manual=frame(on,3,take+"-manual");
            if(!classic && !NativeBridge.dlssActive()) throw new AssertionError("DLSS was not used");
            if(manual.exposure!=on[27]) throw new AssertionError("changed manual exposure");
            if(Boolean.getBoolean("reportOnly")) return;
            if(!(first.mean>dark.mean+.06 && held.mean>dark.mean+.06 && first.white<.12 && held.white<.12))
                throw new AssertionError("missing pulse or image clipped");
            if(!(first.exposure<dark.exposure*.25 && Math.abs(first.mean-held.mean)<.18))
                throw new AssertionError("pulse metering");
            if(Math.abs(recovery.exposure/dark.exposure-1)>.08 || Math.abs(after.mean-dark.mean)>.035)
                throw new AssertionError("pulse contaminated subsequent frames");
            System.out.println("PASS flash metering, reconstruction, exposure recovery and manual control");
        } finally { NativeBridge.close(); }
    }
}
