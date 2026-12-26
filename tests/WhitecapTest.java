import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import static dev.spectralgi.api.RayBatch.Vec3;

/** Probe whitewater coverage directly instead of inferring area from
 * noisy radiance, specular glints, a denoiser or a display look. */
public final class WhitecapTest {
    static final Vec3 DOWN = new Vec3(0,-1,0), UP = new Vec3(0,1,0);
    static final int COUNT = 32768;

    static void sheet(ByteBuffer q, float y, int material) {
        for (int i=0; i<4; ++i)
            q.putFloat(i<2 ? -80 : 80).putFloat(y).putFloat(i==0 || i==3 ? -80 : 80)
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(material);
    }

    static SceneSnapshot pool(float wind, float strength, float time, boolean roof) {
        var scene = new SceneSnapshot();
        float[] c = scene.camera;
        c[1]=5; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.5f; c[13]=1; c[15]=c[17]=1; c[18]=time; c[23]=154; c[27]=1;
        scene.camera = Environment.from(c).wind(.42f,wind).waves(true,1).cascades(false)
                .waveSpectrum(true).whitecaps(strength).snapshot();
        scene.atlasW=scene.atlasH=1;
        scene.atlas=ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).putInt(0,-1);
        var q = ByteBuffer.allocateDirect(200).order(ByteOrder.nativeOrder());
        sheet(q,1,3);
        if (roof) sheet(q,6,0);
        scene.sections.add(new SceneSnapshot.Section(0,0,0,roof ? 2 : 1,q.flip()));
        return scene;
    }

    static float[] query(SceneSnapshot shot) {
        var b = new RayBatch(COUNT*2);
        var rng = new Random(486);
        for (int i=0; i<COUNT; i++) {
            float x=rng.nextFloat()*128-64, z=rng.nextFloat()*128-64;
            b.intersect(new Vec3(x,2,z), DOWN,435,2,0);
            b.intersect(new Vec3(x,0,z), UP,680,2,0);
        }
        try (var scene = RayScene.open(shot)) {
            scene.trace(b);
        }
        float[] values = new float[COUNT];
        double sum=0, power=0, error=0;
        float peak=0;
        for (int i=0; i<COUNT; i++) {
            var a=b.get(2*i);
            var d=b.get(2*i+1);
            float v=a.coverage();
            if (a.kind()!=3 || d.kind()!=3 || !(v>=0 && v<=1 && v==d.coverage()))
                throw new AssertionError("One-sided or invalid foam at "+i+" "+v+" vs "+d.coverage());
            if (v>0) {
                double base=a.albedo().y()/.97783654;
                if (!(base>=.1389 && base<=.3601)) throw new AssertionError("Foam density "+base);
                // NASA pure liquid absorption at 435 and 680 nm.
                double blue=base*Math.exp(-Math.sqrt(.0103*.00530));
                double red=base*Math.exp(-Math.sqrt(.0103*.465));
                error=Math.max(error,Math.abs(a.reflectance()-blue));
                error=Math.max(error,Math.abs(d.reflectance()-red));
                power+=v*base;
            }
            sum+=v;
            peak=Math.max(peak,v);
            values[i]=v;
        }
        if (!(error<3.e-6)) throw new AssertionError("Foam absorption "+error);
        double mean=sum==0 ? 0 : power/sum;
        if (sum>0 && !(mean>.21 && mean<.35)) throw new AssertionError("Age mixture "+mean);
        System.out.printf(Locale.ROOT, "Wind %.1f time %.3f strength %.2f area %.5f%% peak %.4f R0 %.4f error %.3g%n",
                shot.camera[37],shot.camera[18],Environment.from(shot.camera).whitecaps(),100*sum/COUNT,peak,mean,error);
        return values;
    }

    static double mean(float[] a) {
        double sum=0;
        for (float v:a) sum+=v;
        return sum/a.length;
    }

    public static void main(String[] args) {
        var a=query(pool(14,1,31,false));
        var b=query(pool(8.3f,1,31,false));
        var c=query(pool(22,1,31,false));
        if (!(mean(b)>.0003 && mean(b)<.005 && mean(a)>.008 && mean(a)<.035 &&
                mean(c)>mean(a) && mean(c)<.09)) throw new AssertionError("Open water coverage");
        if (mean(query(pool(22,1,31,true)))!=0 || mean(query(pool(22,0,31,false)))!=0 ||
                mean(query(pool(3.8f,1,31,false)))!=0) throw new AssertionError("Sheltered or disabled");
        var half=query(pool(14,.5f,31,false));
        for (int i=0; i<COUNT; ++i) if (Math.abs(a[i]-2*half[i])>1e-6)
            throw new AssertionError("Strength changed the phase");
        if (Arrays.equals(a,query(pool(14,1,31.5f,false)))) throw new AssertionError("Frozen wave");
        var replay=pool(14,1,31,false);
        replay.camera=GraphicsProgram.compile("spectralgi 1\npost=value\n").apply(replay.camera);
        if (!Arrays.equals(a,query(replay))) throw new AssertionError("Random-access replay");
        System.out.println("PASS shelter, whitecap area, reciprocal visibility, strength, motion and replay");
    }
}
