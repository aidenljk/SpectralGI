import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.StandardObserver;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** The published table, its public Java interface, and the shader's spectral readout. */
public final class ObserverTest {
    static void near(double actual, double expected, double tolerance) {
        if (!(Math.abs(actual - expected) <= tolerance)) throw new AssertionError(actual+" vs "+expected);
    }
    static void standard() {
        double x=0,y=0,z=0;
        for(int nm=360;nm<=830;++nm) {
            var q=StandardObserver.xyz(nm);
            x+=q.x(); y+=q.y(); z+=q.z();
        }
        // Column sums and validation row supplied with the CIE data.
        near(x,106.865469489595,1e-10);
        near(y,106.8569171011719,1e-10);
        near(z,106.892251278636,1e-10);
        var control=StandardObserver.xyz(479);
        near(control.x(),.1042979,1e-13);
        near(control.y(),.1334528,1e-13);
        near(control.z(),.8566193,1e-13);
        near(StandardObserver.xyz(450).y(),.038,1e-13);
        near(StandardObserver.xyz(680).y(),.017,1e-13);
        near(StandardObserver.xyz(355).y(),0,0);
        near(StandardObserver.xyz(831).z(),0,0);
        near(StandardObserver.xyz(479.25).x(),control.x()*.75+StandardObserver.xyz(480).x()*.25,1e-14);
        var white=StandardObserver.integrate(nm -> 1);
        near(white.r(),1,1e-14); near(white.g(),1,1e-14); near(white.b(),1,1e-14);
        var line=StandardObserver.integrate(nm -> Math.exp(-Math.pow((nm-535)/19,2)));
        near(line.r(),-.145852258,1e-7); near(line.g(),.462053981,1e-7); near(line.b(),-.040821786,1e-7);
        try { StandardObserver.xyz(Double.NaN); throw new AssertionError("NaN wavelength"); }
        catch(IllegalArgumentException expected) {}
        try { StandardObserver.integrate(nm -> Double.POSITIVE_INFINITY); throw new AssertionError("invalid spectrum"); }
        catch(IllegalArgumentException expected) {}
    }

    static final int[] COLOURS={0x000000,0x02090a,0x2e032e,0x11163e,0x2221cc,0x2e3235,0x01026a,
            0x102e0a,0x20e05a,0x67b1e0,0x121212,0xd60319,0x90974b,0xa37748,0xececec,0xe0dca3};
    static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }
    static SceneSnapshot stripes() {
        SceneSnapshot s=new SceneSnapshot();
        s.camera[1]=1; s.camera[4]=-1; s.camera[6]=1; s.camera[11]=-1;
        s.camera[12]=.5f; s.camera[13]=1;
        s.camera[15]=s.camera[17]=1; s.camera[18]=-1; s.camera[23]=48; s.camera[27]=1;
        s.atlasW=COLOURS.length; s.atlasH=1; s.atlas=buffer(4*s.atlasW);
        ByteBuffer q=buffer(100*s.atlasW);
        for(int j=0;j<s.atlasW;j++) {
            int col=COLOURS[j];
            s.atlas.put((byte)(col>>16)).put((byte)(col>>8)).put((byte)col).put((byte)255);
            for(int k=0;k<4;k++) q.putFloat(k<2?j:j+1).putFloat(0).putFloat(k==0||k==3?0:1)
                    .putFloat((j+.5f)/s.atlasW).putFloat(.5f).putInt(-1);
            q.putInt(0);
        }
        s.atlas.flip();
        s.sections.add(new SceneSnapshot.Section(0,0,0,s.atlasW,q.flip()));
        return s;
    }
    static double srgb(double value) {
        return 255*(value<=.0031308?12.92*value:1.055*Math.pow(value,1/2.4)-.055);
    }
    static void gpu() {
        final int steps=8,count=470*steps+1;
        RayBatch batch=new RayBatch(COLOURS.length*count);
        var down=new RayBatch.Vec3(0,-1,0);
        double error=0,codeError=0;
        try(RayScene scene=RayScene.open(stripes())) {
            for(int j=0;j<COLOURS.length;++j) {
                var eye=new RayBatch.Vec3(j+.5f,1,.5f);
                for(int i=0;i<count;++i) batch.intersect(eye,down,360+i/(float)steps,2,RayBatch.LOOK);
            }
            scene.trace(batch);
            for(int j=0;j<COLOURS.length;++j) {
                double[] channel=new double[3];
                for(int i=0;i<count;++i) {
                    var hit=batch.get(j*count+i);
                    if(hit.event()!=RayBatch.Event.SURFACE || hit.quad()!=j ||
                            !(hit.reflectance()>=0 && hit.reflectance()<=1)) throw new AssertionError("bad spectrum");
                    var ref=StandardObserver.rgb(hit.nm());
                    var actual=hit.observer();
                    error=Math.max(error,Math.abs(actual.x()-ref.r()));
                    error=Math.max(error,Math.abs(actual.y()-ref.g()));
                    error=Math.max(error,Math.abs(actual.z()-ref.b()));
                    double scale=hit.reflectance()*(i==0||i==count-1?.5:1)/steps;
                    channel[0]+=scale*actual.x(); channel[1]+=scale*actual.y(); channel[2]+=scale*actual.z();
                }
                for(int c=0;c<3;++c) {
                    int v=(COLOURS[j]>>(8*(2-c)))&255;
                    codeError=Math.max(codeError,Math.abs(srgb(channel[c])-v));
                }
            }
        }
        System.out.printf(Locale.ROOT,"%d samples, max detector difference %.8g, max sRGB code error %.5f%n",
                          batch.size(),error,codeError);
        near(error,0,1.5e-8);
        near(codeError,0,.5);
    }
    public static void main(String[] args) {
        standard();
        if(!Boolean.getBoolean("cpuOnly")) gpu();
        System.out.println("PASS standard observer, interpolation and linear colour");
    }
}
