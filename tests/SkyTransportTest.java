import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Linear sky probes through the actual realtime path. The reference uses 64 heights, 193 solar
 * angles, 32 x 16 directions, 120 segments, 18 orders and 162 wavelengths. No terrain or clouds. */
public final class SkyTransportTest {
    private static final int SIDE = 32;
    private static final ByteBuffer IMAGE = ByteBuffer.allocateDirect(16*SIDE*SIDE).order(ByteOrder.nativeOrder());

    static double[] view(String label, float elevation, float y, int side, float haze, float height) {
        float[] c = new float[32];
        float r = (float)Math.sqrt(1-y*y);
        c[1] = height;
        c[3] = side*r; c[4] = y;
        c[8] = side; c[9] = -side*y; c[10] = r;
        c[12] = .0001f; c[13] = 1; c[23] = 256; c[27] = 1; c[29] = 1;
        c = Environment.from(c).sun((float)Math.sqrt(1-elevation*elevation),elevation,0,1,0)
                .sky(true,haze).clouds(false,0,192,96,1).night(0,0).weather(0,0,0,0).snapshot();
        NativeBridge.render(0,SIDE,SIDE,c,1,4,0);
        NativeBridge.readLinear(IMAGE);
        double[] rgb = new double[3];
        for (int i = 0; i < SIDE*SIDE; i++) for (int k = 0; k < 3; k++) {
            float v = IMAGE.getFloat(i*16+k*4);
            if (!Float.isFinite(v) || v < 0) throw new AssertionError("non-finite or negative sky");
            rgb[k] += v/(SIDE*SIDE);
        }
        System.out.printf(Locale.ROOT,"%s %.8f %.8f %.8f%n",label,rgb[0],rgb[1],rgb[2]);
        return rgb;
    }


    private static void horizon() {
        // Both elevations round to zero at live resolution. The actual
        // key changes from a solar disc in +X to a lunar disc in -X.
        var pack = GraphicsProgram.compile("spectralgi 1\nsky=0\nkey=step(0,dir.x)*.001");
        for (float y : new float[] {.0001f,0.f,-.0001f,.0001f,-.0001f}) {
            float[] c = new float[32];
            c[1]=85; c[3]=y>0?1:-1; c[8]=c[3]; c[10]=1;
            c[12]=.0001f; c[13]=1; c[23]=256; c[27]=1;
            c=Environment.from(c).sun(1,y,0,1,1).sky(true,2.2f)
                    .clouds(false,0,192,96,1).night(0,0).snapshot();
            NativeBridge.render(0,SIDE,SIDE,pack.apply(c),1,4,0);
            NativeBridge.readLinear(IMAGE);
            float g=IMAGE.getFloat(4);
            if (!(y>0 ? g>1 : g==0)) throw new AssertionError("Stale key at "+y+" green "+g);
        }
    }

    private static double error(double[] rgb, double... expected) {
        double sum = 0, scale = 0;
        for (int k = 0; k < 3; k++) {
            double v = rgb[k]-expected[k];
            sum += v*v;
            scale += expected[k]*expected[k];
        }
        return Math.sqrt(sum/scale);
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).putInt(0,-1));
            double[] zenith = view("zenith",.5f,1,1,2.2f,85);
            double[] east = view("east",.5f,.03f,1,2.2f,85);
            double[] west = view("west",.5f,.03f,-1,2.2f,85);
            double[] low = view("low",.15f,.03f,1,2.2f,85);
            double[] sunset = view("sunset",0,.03f,1,2.2f,85);
            double[] dusk = view("twilight",-.08f,.03f,1,2.2f,85);
            double[] hazy = view("turbid",.5f,1,1,9,85);
            double[] high = view("altitude",.5f,1,1,2.2f,2800);
            double[] restored = view("restored",.5f,1,1,2.2f,85);
            // The two low-sun fixtures include the additive night floor.
            double max = 0;
            max = Math.max(max,error(zenith,.05440990,.12591602,.29053479));
            max = Math.max(max,error(east,1.30260028,1.83498153,1.87139578));
            max = Math.max(max,error(west,.84843308,1.31032921,1.45163836));
            max = Math.max(max,error(low,2.52258152,2.70763940,1.63220676));
            max = Math.max(max,error(sunset,.681439,.336061,.057349));
            max = Math.max(max,error(dusk,.024915,.017035,.007055));
            System.out.printf(Locale.ROOT,"max directional relative error %.7f%n",max);
            if (max > .018)
                throw new AssertionError("angular sky transport");
            if (error(restored,zenith)>.0002 || error(hazy,zenith)<.01 || error(high,zenith)<.1)
                throw new AssertionError("sky cache invalidation");
            horizon();
            System.out.println("PASS sky transport");
        } finally { NativeBridge.close(); }
    }
}
