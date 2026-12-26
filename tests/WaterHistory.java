import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Locale;
import javax.imageio.ImageIO;

/** Measure reconstruction lag without equating actual wave motion to noise.
 * Render a moving sequence, freeze at its last time, let exactly the same
 * camera and water settle, then compare. Run again with SPECTRALGI_WATER_MOTION=0.
 * This is a reconstruction stability test, not a radiometric reference.
 */
public final class WaterHistory {
    private static final int W = Integer.getInteger("width", 1152);
    private static final int H = Integer.getInteger("height", 648);
    private static final int RUN = Integer.getInteger("run", 40);
    private static final int HOLD = Integer.getInteger("hold", 72);
    private static final int REPEATS = Integer.getInteger("phases", 6);
    private static final int FLAGS = Integer.getInteger("flags", 15);
    private static final float DT = Float.parseFloat(System.getProperty("timestep", "0.01666667"));
    private static final ByteBuffer rgb = ByteBuffer.allocateDirect(Math.multiplyExact(4, Math.multiplyExact(W,H)));

    private static void capture(float[] image, String name) throws Exception {
        if (!NativeBridge.dlssActive()) throw new IllegalStateException(NativeBridge.dlssStatus());
        NativeBridge.readback(rgb);
        BufferedImage png = name == null ? null : new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        for (int i=0; i<image.length; i++) {
            int r = rgb.get(4*i)&255, g = rgb.get(4*i+1)&255, b = rgb.get(4*i+2)&255;
            image[i] = .2126f*r + .7152f*g + .0722f*b;
            if (png != null) png.setRGB(i%W,H-1-i/W,(r<<16)|(g<<8)|b);
        }
        if (png != null) ImageIO.write(png, "png", Path.of(name+".png").toFile());
    }

    private static void run(Path file, int[] size) throws Exception {
        SceneSnapshot s = SceneSnapshot.load(file);
        float[] c=s.camera.clone();
        if (c.length<128 || ((int)c[32]&4)==0) throw new IllegalArgumentException("Need a capture with waves");
        c[13]=(float)W/H;
        c[27]=s.exposure;
        c[32]=(int)c[32]|64;
        s.uploadRealtime();
        float[] animated=new float[W*H], still=animated.clone();
        int x0=W/12,x1=W-x0,y0=H/18,y1=c[19]>.5f?H-y0:H/2;
        double ae=0, sq=0, sharp=0, target=0;
        int count=0;
        String id=file.toAbsolutePath().getParent().getFileName()+"-"+file.getFileName().toString().replace(".sgscene","");
        for(int q=0;q<REPEATS;q++) {
            boolean save=q==0 && Boolean.getBoolean("png");
            for(int i=0;i<RUN+HOLD;i++) {
                if(i<RUN) {
                    c[18]+=DT;
                    if(c[49]>0) c[48]+=DT*c[37];
                }
                NativeBridge.render(0,size[0],size[1],c,FLAGS,12,320);
                if(i==RUN-1) capture(animated,save?id+"-moving":null);
            }
            capture(still,save?id+"-frozen":null);
            double e=0;
            for(int y=y0;y<y1;y++) for(int x=x0;x<x1;x++) {
                int i=y*W+x;
                double d=animated[i]-still[i];
                e+=Math.abs(d);
                sq+=d*d;
                sharp+=Math.abs(animated[i]-animated[i+1])+Math.abs(animated[i]-animated[i+W]);
                target+=Math.abs(still[i]-still[i+1])+Math.abs(still[i]-still[i+W]);
                count++;
            }
            ae+=e;
            System.out.printf("%s phase %d |Y| %.5f%n",id,q,e/((x1-x0)*(y1-y0)));
        }
        if (target<=0 || !Double.isFinite(sq)) throw new AssertionError("Missing image");
        System.out.printf("history %s MAE %.5f RMS %.5f variation %.6f ref %.5f%n",
                          id,ae/count,Math.sqrt(sq/count),sharp/target,target/(2*count));
    }

    public static void main(String[] files) throws Exception {
        Locale.setDefault(Locale.ROOT);
        if(files.length==0 || RUN<1 || HOLD<1 || REPEATS<1 || !Float.isFinite(DT))
            throw new IllegalArgumentException("WaterHistory <scene.sgscene> [...]");
        NativeBridge.load();
        try {
            int[] size=NativeBridge.dlss(W,H,Integer.getInteger("mode",3));
            if(size==null) throw new IllegalStateException(NativeBridge.dlssStatus());
            System.out.printf("%dx%d -> %dx%d flags %d, %d phases %d moving %d frozen, step %.5f%n",
                              size[0],size[1],W,H,FLAGS,REPEATS,RUN,HOLD,DT);
            for(String file:files) run(Path.of(file),size);
        } finally { NativeBridge.close(); }
    }
}
