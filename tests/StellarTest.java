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

/** Two isolated stars with different colours. Resolve their spectra and
 * compare a quadrature against the live, GPU and Embree camera paths. */
public final class StellarTest {
    static final int W=48,H=32,N=W*H;
    static final Vec3 RED=midnight(3.73352903,.33479622),BLUE=midnight(3.51331722,-.19480182);
    static final float[] PROBES={430,560,685};

    // J2000 position of Arcturus and Spica in the midnight sky for zero sun tilt.
    static Vec3 midnight(double ra,double dec) {
        double r=Math.cos(dec);
        return new Vec3((float)(-r*Math.sin(ra)),(float)(-r*Math.cos(ra)),(float)-Math.sin(dec));
    }
    static void check(boolean ok,String reason) { if(!ok) throw new AssertionError(reason); }
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static SceneSnapshot scene(float strength,boolean cloud,String program) {
        var s=new SceneSnapshot();
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=bytes(4).putInt(0,-1);
        var floor=bytes(100);
        for(int i=0;i<4;i++) floor.putFloat(i<2?0:16).putFloat(0).putFloat(i==0||i==3?0:16)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0,4,0,1,floor.putInt(0).flip()));
        float[] c=s.camera;
        c[0]=c[2]=8; c[1]=75; c[3]=RED.x(); c[4]=RED.y(); c[5]=RED.z();
        Vec3 right=new Vec3(RED.z(),0,-RED.x()).unit();
        c[6]=right.x(); c[8]=right.z();
        c[9]=-RED.y()*right.z(); c[10]=RED.x()*right.z()-right.x()*RED.z(); c[11]=right.x()*RED.y();
        c[12]=.000012f; c[13]=(float)W/H; c[23]=400; c[27]=1;
        c=Environment.from(c).sun(0,-1,0,0,0).sky(true,2.2f)
                .clouds(cloud,1,140,100,1).night(strength,0).stellarSky(true).snapshot();
        if(!program.isEmpty()) c=GraphicsProgram.compile("spectralgi 1\n"+program).apply(c);
        s.camera=c;
        return s;
    }

    static double[] probes(SceneSnapshot source) {
        try(var scene=RayScene.open(source)) {
            var b=new RayBatch(500);
            for(var d:new Vec3[]{RED,BLUE}) for(float nm:PROBES) scene.primary(b,d,nm,3,0);
            for(int i=0;i<470;i++) scene.primary(b,RED,360.5f+i,3,0);
            scene.trace(b);
            double[] out=new double[7];
            for(int i=0;i<b.size();i++) {
                var r=b.get(i);
                check(r.event()==RayBatch.Event.SKY && r.radiance()>=0,"star visibility");
                if(i<6) out[i]=r.radiance();
                else out[6]+=r.radiance()*r.observer().y();
            }
            return out;
        }
    }
    static double green(ByteBuffer b,boolean rgb) {
        double total=0;
        for(int i=0;i<N;i++) {
            float sum=b.getFloat(16*i+4),count=b.getFloat(16*i+12);
            check(count>0 && Float.isFinite(sum),"partial film");
            total+=rgb?sum:sum/count;
        }
        return total/N;
    }
    static double live(float[] c,int flags) {
        var b=bytes(N*16);
        for(int i=0;i<(flags==37?4:192);i++) NativeBridge.render(0,W,H,c,flags,3,0);
        NativeBridge.readLinear(b);
        return green(b,true);
    }
    // With zero star gain the two skies still have different night floors.
    // Compare each direction of the switch to a cold bake at the same gain.
    static void nightFloor(SceneSnapshot off) {
        float[] classic=Environment.from(off.camera).stellarSky(false).snapshot();
        off.uploadRealtime();
        double catalogue=live(off.camera,37);
        double toClassic=live(classic,37);
        // Geometry resets retain the sky. Change turbidity to evict it.
        live(Environment.from(classic).sky(true,3).snapshot(),37);
        double legacy=live(classic,37);
        double toCatalogue=live(off.camera,37);
        System.out.printf("green floor cold %.9f %.9f switched %.9f %.9f%n",
                catalogue,legacy,toCatalogue,toClassic);
        check(catalogue>0 && legacy>2*catalogue,"night floors");
        check(Math.abs(toCatalogue/catalogue-1)<.002 && Math.abs(toClassic/legacy-1)<.002,
                "stale sky at zero stellar gain");
    }

    static double photo(float[] c,boolean cpu) throws Exception {
        int n=128;
        var film=bytes(N*16);
        float[] config={0,3,1,1,0,8,1,0,0,1,0,0,1,0,.012f,.5f,0,23,0,.05f,.75f,.3f,0};
        NativeBridge.offlineBegin(W,H,config,c,null,true);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,n);
            NativeBridge.offlineCpuStart(4);
            try {
                long limit=System.nanoTime()+45_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<n && System.nanoTime()<limit) Thread.sleep(5);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(film,null,null,null);
        } else {
            for(int i=0;i<n;i+=16) NativeBridge.offlineRender(16,0,0,W,H);
            NativeBridge.offlineRead(film,null,null,null,null);
        }
        return green(film,false);
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        var on=scene(1,false,"");
        var off=scene(0,false,"");
        try {
            double[] a=probes(on),b=probes(off);
            double red=(a[0]-b[0])/(a[2]-b[2]),blue=(a[3]-b[3])/(a[5]-b[5]);
            double blocked=probes(scene(1,true,"cloud=1"))[1];
            System.out.printf("Arcturus B/R %.5f Spica B/R %.5f peak %.6f cloudy %.6f%n",red,blue,a[1],blocked);
            check(red<.8 && blue>2 && a[1]>.1 && a[4]>.07,"colour temperature or orientation");
            check(blocked<a[1]*.3,"unattenuated behind cloud");
            check(probes(scene(1,false,"sky=0"))[1]==0,"sky override");
            check(Math.abs(probes(scene(1,false,"illuminant=.5*value"))[1]/a[1]-.5)<.0001,"illuminant scaling");
            NativeBridge.load();
            nightFloor(off);
            on.uploadRealtime();
            double dark=live(off.camera,37),rgb=live(on.camera,37);
            double spectral=live(on.camera,37|NativeBridge.SPECTRAL_WALK);
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,on.atlas);
            NativeBridge.offlineSection(0,4,0,on.sections.get(0).quads(),1);
            double gpu=photo(on.camera,false),cpu=photo(on.camera,true);
            System.out.printf("green integral %.7f RGB %.7f off %.7f spectral %.7f GPU %.7f CPU %.7f%n",
                    a[6],rgb,dark,spectral,gpu,cpu);
            check(dark<rgb*.02,"removed star");
            for(double value:new double[]{rgb,spectral,gpu,cpu})
                check(Math.abs(value/a[6]-1)<.008,"integrated brightness");
            System.out.println("PASS stellar catalogue and spectral flux");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
