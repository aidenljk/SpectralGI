import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.WaterExclusion;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Locale;

/** Run after shots-ripples.txt -Full in a throw-away coast world. First
 *  inspect the events saved by the ordinary entity path. Then introduce a
 *  repeatable pulse on otherwise still water, without changing the mesh. */
public final class WakeCaptureTest {
    static final int W=480,H=270;
    static final int SAMPLES=32;
    static SceneSnapshot load(Path folder,String name) throws Exception {
        var scene=SceneSnapshot.load(folder.resolve(name+".sgscene"));
        float[] c=scene.camera;
        if(c.length<128 || ((int)c[32]&32)==0) throw new AssertionError("missing solver "+name);
        System.out.printf(Locale.ROOT,"%s %d events, eye %.2f %.2f %.2f%n",name,(int)c[63],
                c[0]+scene.originX,c[1],c[2]+scene.originZ);
        for(int i=0;i<(int)c[63];i++) {
            int k=64+i*5;
            System.out.printf(Locale.ROOT,"  (%.3f %.3f %.3f) age %.3f strength %.4f%n",
                    c[k]+scene.originX,c[k+1],c[k+2]+scene.originZ,c[k+3],c[k+4]);
        }
        var hull=Environment.from(c).hull();
        if(hull!=null) {
            var p=hull.positions();
            int last=p.length-2;
            System.out.printf(Locale.ROOT,"  moving hull %d samples, dt %.3f age %.3f: (%.2f,%.2f) to (%.2f,%.2f) level %.3f%n",
                    hull.size(),hull.interval(),hull.age(),scene.originX+p[0],scene.originZ+p[1],
                    scene.originX+p[last],scene.originZ+p[last+1],hull.level());
        }
        return scene;
    }
    static dev.spectralgi.api.HullTrack capturedPath(SceneSnapshot scene,SceneSnapshot still) {
        var env=Environment.from(scene.camera);
        if(env.hull()==null) return null;
        var h=env.translateEvents((float)(scene.originX-still.originX),(float)(scene.originZ-still.originZ)).hull();
        var points=h.positions();
        if(Math.abs(points[0]+still.originX-1064)>7 || Math.abs(points[1]+still.originZ-825)>7 ||
                Math.abs(h.level()-62.9f)>.3f || h.age()>=1.7f)
            throw new AssertionError("unrelated hull");
        return h;
    }
    static int eventsNearBoat(SceneSnapshot scene) {
        int n=0;
        float[] c=scene.camera;
        for(int i=0;i<(int)c[63];i++) {
            int k=64+i*5;
            if(Math.abs(c[k]+scene.originX-1064)<4 && Math.abs(c[k+2]+scene.originZ-825)<5 &&
                    Math.abs(c[k+1]-62.9f)<.3f && c[k+3]>=0 && c[k+3]<1.7f && c[k+4]>.02f) n++;
        }
        return n;
    }
    static float[] render(SceneSnapshot scene,float[] c) {
        // Real-time frame numbers continue advancing across scene uploads.
        // Use a new photo film with the same seed for each optical field.
        float[] settings={0,3,1,1,0,8,1,1,1,1,0,0,1,0,.012f,.5f,0,1889,0,
                .05f,.75f,.3f,0,scene.cameraMedium&65535,scene.cameraMedium>>>16};
        c[13]=(float)W/H;
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        NativeBridge.offlineRender(SAMPLES,0,0,W,H);
        var film=ByteBuffer.allocateDirect(16*W*H).order(ByteOrder.nativeOrder());
        NativeBridge.offlineRead(film,null,null,null,null);
        var data=new float[4*W*H];
        film.asFloatBuffer().get(data);
        for(int i=0;i<W*H;i++) if(data[4*i+3]!=SAMPLES) throw new AssertionError("history reset");
        return data;
    }
    static double delta(float[] a,float[] b) {
        double diff=0,total=0;
        for(int i=0;i<a.length;i++) if(i%4!=3) {
            diff+=Math.abs(a[i]-b[i]);
            total+=Math.abs(a[i]);
        }
        return diff/total;
    }
    // A small shift of the reflected solar disc can dominate linear
    // absolute error. Also require a distributed change in darker water.
    static double logDelta(float[] a,float[] b) {
        double sum=0;
        for(int i=0;i<a.length;i++) if(i%4!=3) {
            double x=Math.max(0,a[i]/SAMPLES),y=Math.max(0,b[i]/SAMPLES);
            sum+=Math.abs(Math.log(.015+x)-Math.log(.015+y));
        }
        return sum/(3*W*H);
    }
    static int[] footprint(SceneSnapshot scene,Vec3 center) {
        int side=128;
        int[] result=new int[side*side];
        var q=new RayBatch(result.length);
        try(var s=RayScene.open(scene)) {
            for(int j=0;j<side;j++) for(int i=0;i<side;i++) {
                var o=new Vec3(center.x()+(i-63.5f)/48,center.y()+2,center.z()+(j-63.5f)/48);
                q.intersect(o,new Vec3(0,-1,0),550,10,RayBatch.LOOK);
            }
            s.trace(q);
            for(int i=0;i<result.length;i++) result[i]=q.get(i).kind();
        }
        return result;
    }
    static void checkMask(SceneSnapshot scene) {
        for(var section:scene.sections) if(section.y()>=SceneSnapshot.ENTITY_KEY_Y/2) {
            var b=section.quads().duplicate().order(ByteOrder.nativeOrder());
            for(int i=0;i<section.count();i++) {
                int p=100*i;
                if(b.getInt(p+96)!=WaterExclusion.TAG) continue;
                var c=new Vec3((float)(16.*section.x()-scene.originX)+b.getFloat(p),
                        (section.y()-SceneSnapshot.ENTITY_KEY_Y)*16+b.getFloat(p+4),
                        (float)(16.*section.z()-scene.originZ)+b.getFloat(p+8));
                int[] dry=footprint(scene,c),wet;
                // A degenerate control record is invisible and excludes
                // no water. All actual geometry remains in place.
                float[] v={b.getFloat(p+24),b.getFloat(p+28),b.getFloat(p+32)};
                try {
                    for(int k=0;k<3;k++) b.putFloat(p+24+k*4,b.getFloat(p+k*4));
                    wet=footprint(scene,c);
                } finally {
                    for(int k=0;k<3;k++) b.putFloat(p+24+k*4,v[k]);
                }
                // The central 0.6 m square of a vanilla boat must remain
                // dry at the bottom of the deepest allowed trough.
                int deck=0,gap=0;
                for(int y=50;y<=77;y++) for(int x=50;x<=77;x++)
                    if(dry[128*y+x]==3) throw new AssertionError("water in the cabin at "+x+","+y);
                for(int k=0;k<dry.length;k++) if(wet[k]!=dry[k]) {
                    if(wet[k]!=3) throw new AssertionError("changed a non-water hit");
                    if(dry[k]==4) deck++;
                    else gap++;
                }
                System.out.printf(Locale.ROOT,"dry interior %.4f %.4f %.4f, deck %d gaps %d%n",
                        c.x()+scene.originX,c.y(),c.z()+scene.originZ,deck,gap);
                if(deck<400 || gap>10) throw new AssertionError("wet deck or missing water outside hull");
                return;
            }
        }
        throw new AssertionError("No entity water mask");
    }
    public static void main(String[] args) throws Exception {
        Path base=Path.of(args[0]);
        var still=load(base,"still");
        var wake=load(base,"wake");
        var cross=load(base,"cross");
        var calm=load(base,"calm");
        var hull=capturedPath(wake,still);
        if(hull==null) hull=capturedPath(cross,still);
        int events=eventsNearBoat(wake)+eventsNearBoat(cross);
        int residual=eventsNearBoat(calm);
        if(Environment.from(calm.camera).hull()!=null) throw new AssertionError("stale hull");
        if(Boolean.getBoolean("mask")) { checkMask(wake); checkMask(cross); }
        NativeBridge.loadOffline();
        try {
            still.uploadOffline();
            var surface=Environment.from(still.camera).waves(true,0).clearImpacts().clearHull();
            var rest=surface.snapshot();
            float x=(float)(1064.5-still.originX),z=(float)(825.25-still.originZ);
            var disturbance=surface.impact(x,62.89f,z,.78f,2.5f).snapshot();
            var other=surface.interactionWaves(false).snapshot();
            var a=render(still,rest);
            var b=render(still,disturbance);
            double ripple=delta(a,b), change=delta(b,render(still,other)), repeat=delta(b,render(still,disturbance));
            System.out.printf(Locale.ROOT,"normalized MAD: pulse %.7g, vs legacy %.7g, replay %.7g%n",ripple,change,repeat);
            if(!(ripple>.0001 && change>.0001 && repeat<.00001)) throw new AssertionError("pulse field");
            if(hull!=null) {
                var pressure=Environment.from(rest).hull(hull).snapshot();
                var wave=render(still,pressure);
                double effect=delta(a,wave), logs=logDelta(a,wave);
                double replay=delta(wave,render(still,pressure));
                System.out.printf(Locale.ROOT,"normalized hull MAD %.7g, log MAD %.7g, replay %.7g%n",effect,logs,replay);
                if(!(Double.isFinite(effect) && logs>.0001 && replay<.00001)) throw new AssertionError("boat pressure");
                if(args.length>1) {
                    still.camera=pressure;
                    still.save(Path.of(args[1],"hull.sgscene"));
                }
            } else if(!Boolean.getBoolean("legacyWake")) throw new AssertionError("no captured hull");
            if(args.length>1) {
                still.camera=rest;
                still.save(Path.of(args[1],"rest.sgscene"));
                still.camera=disturbance;
                still.save(Path.of(args[1],"impact.sgscene"));
            }
            if((hull==null && events==0) || residual!=0) throw new AssertionError("boat events "+events+", stale "+residual);
            System.out.println("PASS moving boats and replayed ripples");
        } finally { NativeBridge.offlineClose(); }
    }
}
