import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Locale;
import static java.nio.file.StandardOpenOption.*;

/** Compare raw camera samples in glass and scattering water. The first JVM
 * disables both the scalar queue and shader execution reordering. */
public final class TransmissionTest {
    static final int W=256, H=128, SIZE=16*W*H;
    static final int GLASS=37; // GI, dispersion and reference accumulation
    static final boolean RECORD="0".equals(System.getenv("SPECTRALGI_TRANSMISSION_MIB"));

    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static void plane(ByteBuffer b,float y,int material) {
        plane(b,y,material,false);
    }

    static void plane(ByteBuffer b,float y,int material,boolean down) {
        for(int v=0;v<4;v++) {
            int i=down?3-v:v;
            b.putFloat(i<2?-32:32).putFloat(y).putFloat(i==0||i==3?-32:32);
            b.putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        b.putInt(material);
    }

    static void compare(FileChannel ref, float[] c, int flags) throws Exception {
        var frame=bytes(SIZE);
        var expected=bytes(SIZE);
        double error=0, energy=0, bias=0;
        for(int k=0;k<7;k++) {
            NativeBridge.render(0,W,H,c,NativeBridge.SPECTRAL_WALK|flags,6,0);
            NativeBridge.readLinear(frame.clear());
            if(RECORD) {
                while(frame.hasRemaining()) ref.write(frame);
            } else {
                expected.clear();
                while(expected.hasRemaining()) if(ref.read(expected)<0) throw new AssertionError("Missing control frame");
            }
            for(int i=0;i<SIZE;i+=4) {
                float a=frame.getFloat(i), b=RECORD?a:expected.getFloat(i);
                double diff=(double)a-b;
                error+=diff*diff;
                energy+=b*b;
                bias+=diff;
            }
        }
        double rms=Math.sqrt(error/energy);
        bias/=7*W*H*3;
        System.out.printf(Locale.ROOT,"transmission energy %.7g relative RMS %.7g mean residual %.7g%n",energy,rms,bias);
        if(!(energy>100 && rms<.00001 && Math.abs(bias)<.00001)) throw new AssertionError("Dispersed film changed");
    }

    public static void main(String[] args) throws Exception {
        if(args.length!=1 || !"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalArgumentException("Use validate.py gpu --only TransmissionTest");
        NativeBridge.load();
        try(var ref=RECORD ? FileChannel.open(Path.of(args[0]),WRITE,CREATE_NEW) : FileChannel.open(Path.of(args[0]),READ)) {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
            var q=bytes(200);
            plane(q,0,1);
            plane(q,-3,5|24<<8);
            NativeBridge.section(0,0,0,q.flip(),2);
            float[] c=new float[32];
            c[1]=1; c[4]=-1; c[6]=1; c[11]=1; c[12]=.35f; c[13]=2;
            c[14]=1; c[15]=.1f; c[17]=1; c[18]=-1; c[23]=96;
            compare(ref,c,GLASS);
            // A custom rule mixture changes both the wavelength and its
            // integration weight. A custom detector also observes signed RGB.
            compare(ref,GraphicsProgram.compile("""
                    spectralgi 1
                    wavelength=.1+exp(-pow((lambda-523)/9,2))
                    sensor=vec3(.25,0,0)
                    spectrum=.6*value
                    """).apply(c),GLASS);

            // The transmitted lanes can scatter before reaching the floor.
            // A submerged diffuse hit can then reach the sky through the
            // pool or die at roulette. The held sample has a fixed seed.
            NativeBridge.reset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,0xffc0c0c0));
            plane(q.clear(),0,3);
            plane(q,-6,0);
            NativeBridge.section(0,0,0,q.flip(),2);
            c[14]=.6f; c[15]=.8f;
            float[] water=Environment.from(c).naturalWater(true).snapshot();
            compare(ref,water,5|NativeBridge.SPECTRAL_BALANCED);

            // Each already dispersed lane leaves a pane and arrives at
            // a second smooth interface before scattering. There must
            // still be room for the front reflection while the water
            // reflection is pending, including in the scalar launch.
            NativeBridge.reset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
            q=bytes(500);
            plane(q,0,1);
            plane(q,-.125f,1,true);
            plane(q,-2,3);
            plane(q,-2.25f,5|(1<<18)|(1<<19));
            plane(q,4,5|(1<<18)|(16<<19),true);
            NativeBridge.section(0,0,0,q.flip(),5);
            compare(ref,c,5);
            if(ref.position()!=ref.size()) throw new AssertionError("Extra frames");
            System.out.println("PASS glass, programmed wavelengths, underwater roulette and a pool through a pane");
        } finally { NativeBridge.close(); }
    }
}
