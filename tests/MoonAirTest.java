import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Match the emitter direction by reversing the Sun. The difference
 * between two night probes should reproduce the daytime air transport
 * multiplied by the lunar reflection ratio at each wavelength. */
public final class MoonAirTest {
    static final float[] NM = {450,500,550,600,650,703,750,655.6f,656.46f,657.4f};
    static final double[] POWER = {1.13049,1.23402,1.38686,1.50966,1.64842,1.76064,1.83308};
    static final Vec3[] DIRECTIONS = {
        new Vec3(0,1,0), new Vec3(.03f,1,0).unit(), new Vec3(.67f,.62f,.5f).unit(),
        new Vec3(-.49f,.28f,-.787f).unit(), new Vec3(-.98f,.14f,0).unit()
    };
    static final int D = DIRECTIONS.length;
    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static SceneSnapshot scene(boolean cloud) {
        var s = new SceneSnapshot();
        s.atlasW = s.atlasH = s.atlasUvRows = 1;
        s.atlas = bytes(4).putInt(0,-1);
        var wall = bytes(100);
        for (int i=0; i<4; i++) {
            float v = i==0||i==3 ? 4:6;
            wall.putFloat(i<2 ? 7:9).putFloat(cloud ? 8:v).putFloat(cloud ? v+3:8)
                    .putFloat(.5f).putFloat(.5f).putInt(0xff000000);
        }
        s.sections.add(new SceneSnapshot.Section(0,cloud ? 21:5,cloud ? 0:16,1,wall.putInt(0).flip()));
        float[] c = s.camera;
        c[0] = c[2] = 8;
        c[1] = 85; c[4] = 1; c[6] = 1; c[11] = 1;
        c[12] = .2f; c[13] = 1; c[23] = 1024; c[27] = 1;
        return s;
    }

    record Sample(double[][] power, double through) {}

    static Sample probe(SceneSnapshot s, float up, int phase, float strength, boolean clouds) {
        float x = (float)Math.sqrt(1-up*up);
        var env = Environment.from(s.camera).sky(true,2.2f).aerialPerspective(!clouds)
                .sun(up>0 ? x:-x,up,0,1,strength).moonPhase(phase)
                .night(0,0).clouds(clouds,1,140,100,1);
        s.camera = env.snapshot();
        if (clouds) s.camera = GraphicsProgram.compile("spectralgi 1\ncloud = 1").apply(s.camera);
        var b = new RayBatch(D*NM.length);
        try (var scene = RayScene.open(s)) {
            for (int i=0; i<D; i++) for (float nm : NM)
                scene.primary(b,i==0 && !clouds ? new Vec3(0,0,1):DIRECTIONS[i],nm,181,0);
            scene.trace(b);
        }
        double[][] q = new double[D][NM.length];
        for (int d=0; d<D; d++) for (int i=0; i<NM.length; i++) {
            var ray = b.get(d*NM.length+i);
            check(ray.event() == (d==0 ? RayBatch.Event.SURFACE : RayBatch.Event.SKY),"target");
            q[d][i] = d==0 ? ray.aerialRadiance():ray.radiance();
            check(q[d][i] >= 0 && Double.isFinite(q[d][i]),"invalid spectrum");
        }
        return new Sample(q,b.get(0).foregroundT());
    }

    static double line(double[] q) { return q[8]/(.5*(q[7]+q[9])); }

    static void air() {
        var s = scene(false);
        var day = probe(s,.6f,-1,0,false);
        var night = probe(s,-.6f,0,1,false);
        var dark = probe(s,-.6f,4,1,false);
        var half = probe(s,-.6f,2,.5f,false);
        check(day.through == night.through && night.through == dark.through,"air extinction");
        for (int d=0; d<D; d++) {
            double err=0,linear=0;
            var q = new double[NM.length];
            for (int k=0; k<NM.length; k++) {
                double delta = night.power[d][k]-dark.power[d][k];
                q[k] = delta;
                check(day.power[d][k]>0 && delta>0,"missing atmospheric light");
                double ratio = 1000*delta/day.power[d][k];
                if (k<POWER.length) err = Math.max(err,Math.abs(ratio/POWER[k]-1));
                linear = Math.max(linear,Math.abs(2*(half.power[d][k]-dark.power[d][k])/delta-1));
            }
            System.out.printf("probe %d day %.8g green %.8g reflectance error %.5g linear error %.5g line %.5f%n",
                    d,day.power[d][2],q[2],err,linear,line(q));
            check(q[2]>0 && err<.012 && linear<.01,"moonlight transfer");
            check(Math.abs(line(q)-.337)<.012,"H-alpha in clear air");
        }
    }

    static void cloud() {
        var s = scene(true);
        var full = probe(s,-.6f,0,1,true);
        var dark = probe(s,-.6f,4,1,true);
        check(full.through == dark.through && full.through < .4,"cloud extinction");
        for (int d=0; d<2; d++) {
            var q = new double[NM.length];
            for (int k=0; k<NM.length; k++) q[k] = full.power[d][k]-dark.power[d][k];
            System.out.printf("cloud %d green %.8g line %.5f T %.5f%n",d,q[2],line(q),full.through);
            check(q[2]>0 && Math.abs(line(q)-.337)<.015,"H-alpha in moonlit cloud");
        }
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        NativeBridge.loadOffline();
        try {
            air();
            cloud();
        } finally { NativeBridge.offlineClose(); }
        System.out.println("PASS reflected moonlight in sky, finite air and cloud");
    }
}
