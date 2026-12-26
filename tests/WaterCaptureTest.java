import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Locale;

/** Replay near-water captures from a vanilla or Sodium world. The scene
 * must have a visible pool of flat water less than 16 blocks away. */
public final class WaterCaptureTest {
    static final int W=512,H=288,N=W*H;
    static final ByteBuffer frame=ByteBuffer.allocateDirect(8*N).order(ByteOrder.nativeOrder());
    static float[] depth(float[] camera,int level,int flags) {
        float[] c=Environment.from(camera).waves(true,1.5f).waterGeometry(level).snapshot();
        c[13]=(float)W/H;
        NativeBridge.render(0,W,H,c,flags,6,0);
        NativeBridge.readbackFrame(frame);
        float[] depth=new float[N];
        for(int i=0;i<N;++i) depth[i]=frame.getFloat(4*(i+N));
        return depth;
    }
    static void replay(Path capture) throws Exception {
        var scene=SceneSnapshot.load(capture);
        scene.uploadRealtime();
        var c=scene.camera.clone();
        if(c[18]<0)c[18]=3.125f;
        var flat=depth(c,0,5);
        var coarse=depth(c,1,5);
        var fine=depth(c,2,5);
        var replay=depth(c,1,5);
        var plain=depth(c,0,5);
        int near=0,moved=0,hole=0,stable=0;
        double peak=0,squared=0,rms=0;
        for(int i=0;i<N;i++) {
            if(!(Float.isFinite(flat[i]) && Float.isFinite(coarse[i]) && Float.isFinite(fine[i])))
                throw new AssertionError("non-finite depth");
            if(flat[i]>15)continue;
            ++near;
            if(flat[i]!=plain[i] || Math.abs(coarse[i]-replay[i])>2e-5f)
                throw new AssertionError("non-repeatable depth "+i+" "+coarse[i]+" "+replay[i]);
            double diff=Math.abs(coarse[i]-flat[i]);
            if(coarse[i]>1000 || fine[i]>1000) ++hole;
            if(diff<=.001)continue;
            ++moved;
            if(diff<1) {
                peak=Math.max(peak,diff);
                squared+=diff*diff;
                ++stable;
                rms+=Math.pow(fine[i]-coarse[i],2);
            }
        }
        System.out.printf(Locale.ROOT,"%s near %d moved %d holes %d inlier rms %.6f max %.5f refinement %.6f%n",
                capture,near,moved,hole,Math.sqrt(squared/stable),peak,Math.sqrt(rms/stable));
        if(near<2000 || moved<.06*near || hole>0 || squared<.00002*stable)
            throw new AssertionError("no coherent near-field displacement");
    }
    public static void main(String[] args) throws Exception {
        if(args.length==0)throw new IllegalArgumentException("Expected near-water .sgscene files");
        NativeBridge.load();
        try {
            for(String arg:args)replay(Path.of(arg));
            System.out.println("PASS captured terrains, near depth, refinement and restoration");
        } finally {NativeBridge.close();}
    }
}
