import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.RayBatch.Vec3;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** A black plate in the last ring of terrain. The only possible source
 * on the plate is a finite cloud segment. No direct surface illumination,
 * clear-air term, display filter, temporal reconstruction or exposure fit. */
public final class SkylineTest {
    private static final int RANGE=224, DEPTH=208, W=32, H=20;
    private static final float[] BANDS={423,550,656.46f,780};
    private static final GraphicsProgram OVERCAST=GraphicsProgram.compile("spectralgi 1\ncloud=1");
    private static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    private static void check(boolean valid,String message) {
        if(!valid) throw new AssertionError(message);
    }

    private static SceneSnapshot wall(float eye,float slope,boolean edge) {
        var s=new SceneSnapshot();
        float[] c=s.camera;
        c[0]=8; c[1]=eye; c[2]=4;
        var d=new Vec3(0,slope,1).unit();
        c[4]=d.y(); c[5]=d.z(); c[6]=-1; c[10]=d.z(); c[11]=-d.y();
        c[12]=.002f; c[13]=(float)W/H; c[23]=384; c[27]=1;
        var env=Environment.from(c).sun(.8f,.6f,0,1,0).sky(true,2.2f)
                .clouds(true,1,192,96,1).cloudRadius(10).night(0,0).aerialPerspective(false);
        if(edge) {
            float[] ranges=new float[24];
            Arrays.fill(ranges,RANGE);
            env.landscape(ranges);
        }
        s.camera=OVERCAST.apply(env.snapshot());
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=bytes(4).putInt(0,-1);
        int y=(int)Math.floor(eye+slope*DEPTH);
        ByteBuffer q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?0:16).putFloat((y&15)+(i==0||i==3?-4:4))
                .putFloat((DEPTH+4)&15).putFloat(.5f).putFloat(.5f).putInt(0xff000000);
        s.sections.add(new SceneSnapshot.Section(0,y>>4,(DEPTH+4)>>4,1,q.putInt(5|(1<<18)).flip()));
        return s;
    }

    private static double[] measure(float eye,float slope,boolean edge) {
        try(var scene=RayScene.open(wall(eye,slope,edge))) {
            var d=new Vec3(0,slope,1).unit();
            var b=new RayBatch(2*BANDS.length);
            for(float nm:BANDS) {
                scene.primary(b,d,nm,181,0);
                b.step(scene.eye(),d,nm,181,0,0,RayBatch.LOOK);
            }
            scene.trace(b);
            double[] a=new double[BANDS.length*2];
            for(int i=0;i<BANDS.length;i++) {
                var hit=b.get(2*i);
                var other=b.get(2*i+1);
                check(hit.event()==RayBatch.Event.SURFACE && hit.kind()==5 && hit.radiance()==0,"target");
                check(Math.abs(hit.distance()*d.z()-DEPTH)<.001,"unexpected depth");
                check(other.distance()==hit.distance() && other.foregroundT()==1 && other.aerialRadiance()==0,
                        "camera aperture leaked into a continuation");
                a[2*i]=hit.foregroundT();
                a[2*i+1]=hit.aerialRadiance();
            }
            return a;
        }
    }

    private static void queries(float eye,float slope,boolean inside) {
        double[] open=measure(eye,slope,false), edge=measure(eye,slope,true);
        double error=0;
        for(int i=0;i<open.length;i++) error=Math.max(error,Math.abs(open[i]-edge[i]));
        System.out.printf(Locale.ROOT,"eye %.2f slope %+.3f front T %.8g L %.8g bounded T %.8g L %.8g max %.9g%n",
                eye,slope,open[2],open[3],edge[2],edge[3],error);
        check(inside?open[2]<.97 && open[3]>.001:open[2]==1 && open[3]==0,"finite control");
        check(error<1e-6,"backdrop on opaque silhouette");
    }

    private static double live(float slope,int flags,boolean display) {
        var s=wall(120,slope,true);
        s.uploadRealtime();
        try {
            if(display) NativeBridge.terrainFog(.75f*RANGE,RANGE,false,.65f,.79f,.88f,1,0);
            for(int i=0;i<8;i++) NativeBridge.render(0,W,H,s.camera,flags,4,0);
            var p=bytes(W*H*16);
            NativeBridge.readLinear(p);
            double y=0;
            for(int i=0;i<W*H;i++) y+=p.getFloat(16*i+4);
            return y/(W*H);
        } finally {
            NativeBridge.terrainFog(0,0,false,0,0,0,0,0);
        }
    }

    // Exercise the optional PBO tail in the host-copy path. The first
    // layer is interpolated from the identity at cloud entry, not from
    // unoccluded sky. A shorter caller buffer must keep the old layout.
    private static void volume(float slope) {
        var s=wall(120,slope,true);
        s.camera[23]=192;
        s.uploadRealtime();
        for(int i=0;i<4;++i) NativeBridge.render(0,W,H,s.camera,9,4,0);
        int old=8*W*H+384*216*4;
        var small=bytes(old+8).putLong(old,0x1122334455667788L);
        var all=bytes(old+384*216*8);
        NativeBridge.readbackFrame(small);
        NativeBridge.readbackFrame(all);
        check(small.getLong(old)==0x1122334455667788L && small.mismatch(all)==old,"optional volume bounds");
        double rise=slope/Math.sqrt(1+slope*slope);
        double start=72/rise, end=Math.min(384,168/rise);
        double t=start>=end?0:Math.clamp((DEPTH*Math.sqrt(1+slope*slope)-start)/(end-start),0,1)*9;
        double sum=0,prev=1;
        for(int k=1;k<=9;++k) {
            int i=old+8*(((k-1)/3*72+36)*384+(k-1)%3*128+64);
            double y=Float.float16ToFloat(all.getShort(i+2));
            double trans=Float.float16ToFloat(all.getShort(i+6));
            check(y>=0 && y<64 && trans>=0 && trans<=prev+.002,"volume light and continuity");
            if(start>=end) check(y==0 && trans==1,"ray outside deck");
            sum+=y*Math.max(0,1-Math.abs(k-t));
            prev=trans;
        }
        System.out.printf(Locale.ROOT,"volume slope %.3f slice %.5f green %.7g T_far %.6g%n",slope,t,sum,prev);
        check(t>0?sum>.01 && Math.abs(sum/live(slope,9,true)-1)<.15:sum==0,"raster segment");
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            queries(120,.22f,false);
            queries(182,.01f,false);
            queries(340,-.17f,false);
            queries(120,.46f,true);
            for(int walk:new int[]{0,NativeBridge.SPECTRAL_WALK}) for(int f:new int[]{33,9}) {
                double rear=live(.22f,f|walk,f==9), front=live(.46f,f|walk,f==9);
                System.out.printf(Locale.ROOT,"flags %d rear %.9g front %.9g%n",f|walk,rear,front);
                check(rear<1e-6 && Math.abs(front)>.001 && Double.isFinite(front),"cloud ordering in live view");
            }
            volume(.01f);
            volume(.46f);
            System.out.println("PASS cloud occlusion and terrain aperture");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
