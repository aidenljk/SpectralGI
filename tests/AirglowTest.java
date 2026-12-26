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

/** Verify sky emission through arbitrary wavelength probes, RGB primary
 * misses, spectral camera paths, Embree and the light proposal on a floor. */
public final class AirglowTest {
    static final int W=64,H=36,N=W*H;
    static final String BLACK="sky=0\nkey=0\n";
    static final String WHITE=BLACK+"airglow=vec3(.32,.08,.1)\nsky_bands=vec3(.5,1,.6)";
    static ByteBuffer bytes(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }
    static void near(String label,double x,double expected,double tol) {
        if (!(Math.abs(x-expected)<=tol)) throw new AssertionError(label+" "+x+" expected "+expected);
    }
    static float[] camera(String code,boolean floor,boolean clouds) {
        float[] c=new float[32];
        c[1]=75; c[4]=floor?-1:1; c[6]=1; c[11]=floor?-1:1;
        c[12]=.32f; c[13]=(float)W/H; c[18]=.5f; c[23]=120; c[27]=1;
        c=Environment.from(c).sky(true,2.2f).sun(.6f,-.8f,0,0,0)
                .clouds(clouds,0,192,104,.75f).night(0,0).weather(0,0,0,0).snapshot();
        return GraphicsProgram.compile("spectralgi 1\n"+code).apply(c);
    }
    static ByteBuffer floor() {
        // Quad coordinates are relative to section (0,4,0). World Y = 64+9 = 73.
        var b=bytes(100);
        for(int i=0;i<4;i++) b.putFloat(i<2?-20:20).putFloat(9).putFloat(i==0||i==3?-20:20)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        return b.putInt(0).flip();
    }
    static void probes() {
        var s=new SceneSnapshot();
        s.atlasW=s.atlasH=1;
        s.atlas=bytes(4).putInt(0,-1);
        s.sections.add(new SceneSnapshot.Section(0,4,0,1,floor()));
        s.camera=camera(BLACK+"""
                airglow = vec3(.75,.3,.025)*max(0,dir.y)
                sky_bands = vec3(exp(-pow((lambda-557.7)/.012,2)),exp(-pow((lambda-630)/2,2)),1)
                """,false,false);
        // The first line is much narrower than a wavelength interval in
        // the RGB proxy. Only a continuous evaluation can resolve it.
        try (var scene=RayScene.open(s)) {
            var b=new RayBatch(6);
            for (float nm:new float[]{557.7f,557.6f,630,412})
                b.intersect(scene.eye(),new Vec3(.6f,.8f,0),nm,0,RayBatch.LOOK);
            b.intersect(scene.eye(),new Vec3(1,.00001f,0),520,0,0);
            b.intersect(scene.eye(),new Vec3(1,-.001f,0),520,0,0);
            scene.trace(b);
            for(int i=0;i<b.size();i++) if(b.get(i).event()!=RayBatch.Event.SKY)
                throw new AssertionError("Probe hit geometry "+i);
            if(!(b.get(0).lightHitPdf()>0)) throw new AssertionError("No sky sampling support");
            near("line",b.get(0).radiance(),.62,.0001);
            near("off line",b.get(1).radiance(),.02,.00001);
            near("red line",b.get(2).radiance(),.26,.0001);
            near("continuum",b.get(3).radiance(),.02,.00001);
            near("horizon",b.get(4).radiance(),0,.0001);
            near("lower hemisphere",b.get(5).radiance(),0,0);
            System.out.printf(Locale.ROOT,"line %.7f background %.7f density %.7f%n",
                    b.get(0).radiance(),b.get(1).radiance(),b.get(0).lightHitPdf());
        }
    }

    static double image(ByteBuffer data,int frames,boolean live) {
        double sum=0;
        for(int i=0;i<N;i++) {
            double count=data.getFloat(i*16+12);
            if(!(count>0) || (frames>0 && count!=frames)) throw new AssertionError("partial film "+count);
            sum+=data.getFloat(i*16+4)/(live?1:count);
        }
        return sum/N;
    }
    static double live(String code,boolean clouds) {
        var c=camera(code,false,clouds);
        int frames=code.contains("sky_bands")?96:3;
        for(int i=0;i<frames;i++) NativeBridge.render(0,W,H,c,37,8,0);
        var film=bytes(N*16);
        NativeBridge.readLinear(film);
        return image(film,frames,true);
    }
    static double offline(boolean cpu,boolean ground,boolean bsdf,int mode) throws Exception {
        int n=cpu?128:256;
        float[] cfg={0,3,1,1,0,8,1,0,0,1,0,0,1,0,.012f,.5f,bsdf?-1:0,7,mode,.05f,.75f,.3f,0};
        NativeBridge.offlineBegin(W,H,cfg,camera(WHITE,ground,false),null,true);
        ByteBuffer film=bytes(N*16);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,n);
            NativeBridge.offlineCpuStart(4);
            try {
                long end=System.nanoTime()+60_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<n && System.nanoTime()<end) Thread.sleep(5);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            int step=mode<2?16:1;
            for(int i=0;i<n;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        return image(film,mode<2?n:0,false);
    }
    public static void main(String[] args) throws Exception {
        probes();
        NativeBridge.load();
        try {
            NativeBridge.reset(); NativeBridge.offlineReset();
            var atlas=bytes(4).putInt(0,0xffbcbcbc);
            NativeBridge.atlas(1,1,atlas); NativeBridge.offlineAtlas(1,1,atlas);
            NativeBridge.section(0,4,0,floor(),1);
            NativeBridge.offlineSection(0,4,0,floor(),1);
            double rgb=live(BLACK+"airglow=vec3(.2,.3,.1)",false);
            double lanes=live(WHITE,false);
            double shade=live(WHITE+"\ncloud=vec3(1,1,1)",true);
            double restored=live(WHITE,false);
            double dark=live(BLACK,false);
            System.out.printf(Locale.ROOT,"live rgb %.6f spectral %.6f behind cloud %.6f restored %.6f black %.6f%n",
                    rgb,lanes,shade,restored,dark);
            near("RGB",rgb,.3,.0002);
            near("packet",lanes,.3,.003);
            near("restored",restored,.3,.003);
            near("occluded",shade,0,.15);
            near("removed",dark,0,1.e-5);
            double gpu=offline(false,false,false,0),cpu=offline(true,false,false,0);
            double mis=offline(false,true,false,0),hit=offline(false,true,true,0);
            System.out.printf(Locale.ROOT,"photo GPU %.7f CPU %.7f floor MIS %.7f hit %.7f%n",gpu,cpu,mis,hit);
            near("photo",gpu,.3,.003);
            near("cpu",cpu,.3,.003);
            if(!(mis>.03)) throw new AssertionError("Sky does not illuminate the floor");
            near("MIS",mis/hit,1,.015);
            if(Boolean.getBoolean("all")) for(int mode:new int[]{1,2,3,4,5,7,6}) {
                double result=offline(false,true,false,mode);
                System.out.printf(Locale.ROOT,"mode %d / PT %.6f%n",mode,result/mis);
                near("floor "+mode,result/mis,1,mode==6?.12:.05);
            }
            System.out.println("PASS additive sky emission");
        } finally {
            NativeBridge.offlineClose(); NativeBridge.close();
        }
    }
}
