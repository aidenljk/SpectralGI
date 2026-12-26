import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.DiffusionProfile;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** One scattering event in a unit furnace. The query weight includes
 * the stochastic choice between the local interface and a spatial exit.
 * Segment attenuation, lighting and the observer play no part here. */
public final class BoundaryBudgetTest {
    private static ByteBuffer data(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }

    private static SceneSnapshot chart(int red,int f0,boolean seam,boolean mask) {
        var s=new SceneSnapshot();
        s.camera=Environment.from(camera()).roughDiffuse(true).subsurface(1).snapshot();
        s.atlasW=s.pbrW=2;
        s.atlasH=s.atlasUvRows=s.pbrH=1;
        s.atlas=data(8).putLong(0,-1L);
        s.normal=data(8).putInt(0,0xffff8000|red).putInt(4,0xffff8000|(seam?161:red));
        int spec=0xffff00f8|(f0<<8);
        s.spec=data(8).putInt(0,spec).putInt(4,seam?(mask?0xff000e82:0xffff0e82):spec);
        ByteBuffer q=data(200);
        int m=new DiffusionProfile(.04,.04,.04,1,true).material();
        for(int i=0;i<2;++i) {
            for(int v=0;v<4;++v) {
                int x=v>1?1:0,z=v==1||v==2?1:0;
                q.putFloat(i+x-1).putFloat(0).putFloat(z-.5f)
                 .putFloat(.125f+.5f*i+.25f*x).putFloat(.25f+.5f*z).putInt(-1);
            }
            q.putInt(m);
        }
        s.sections.add(new SceneSnapshot.Section(0,0,0,2,q.flip()));
        return s;
    }

    private static float[] camera() {
        float[] c=new float[32];
        c[1]=1; c[4]=-1; c[6]=1; c[11]=1; c[12]=.5f; c[13]=1;
        c[15]=1; c[17]=1; c[18]=-1; c[23]=32; c[27]=1;
        return c;
    }

    private static boolean run(String name,int host,int red,int f0,float mu,boolean seam,
                               boolean mask,double lower) {
        final int n=RayBatch.MAX_RAYS;
        var b=new RayBatch(n);
        float x=(float)Math.sqrt(1.-mu*mu);
        Vec3 o=new Vec3(x*.25f-.0001f,mu*.25f,.14f), d=new Vec3(-x,-mu,0);
        var opt=new RayScene.Options(true,true,false,0,64,8,.75f,0);
        try(var scene=RayScene.open(chart(red,f0,seam,mask),opt)) {
            // The same LabPBR channel controls the mask on this solid
            // and would control thin transmission on a cutout.
            var probes=new RayBatch(2);
            for(float px:new float[]{-.5f,.5f})
                probes.intersect(new Vec3(px,.25f,0),new Vec3(0,-1,0),550,0,0);
            scene.trace(probes);
            for(int i=0;i<2;i++) {
                var hit=probes.get(i);
                float expected=i==1 && seam && mask ? 0 : 1;
                if(hit.event()!=RayBatch.Event.SURFACE || hit.diffusionMask()!=expected ||
                        hit.translucency()!=0 || hit.spatial())
                    throw new AssertionError(name+" incorrect incident mask at "+i);
            }
            for(int i=0;i<n;i++) b.step(o,d,550,i+101,host,0,RayBatch.LOOK);
            scene.trace(b);
        }
        double sum=0,square=0;
        int displaced=0,cross=0,wrong=0;
        for(int i=0;i<n;i++) {
            var hit=b.get(i);
            double w=hit.weight();
            if(hit.event()!=RayBatch.Event.SURFACE || !(w>=0 && Double.isFinite(w)))
                throw new AssertionError(name+" invalid event "+hit.event()+" or weight "+w);
            if(hit.diffusionMask()!=1 || hit.translucency()!=0)
                throw new AssertionError(name+" wrong entrance layer on step");
            if(hit.spatial()) {
                displaced++;
                if(hit.origin().x()>.0001f) cross++;
                if(hit.shadingNormal().y()<.9999f) wrong++;
            }
            sum+=w;
            square+=w*w;
        }
        double mean=sum/n;
        double se=Math.sqrt(Math.max(0,square/n-mean*mean)/(n-1));
        System.out.printf(Locale.ROOT,"%s weight %.7f stderr %.7f spatial %d across %d wrong %d%n",
            name,mean,se,displaced,cross,wrong);
        // A legacy uncoupled profile scatters every single ray. Require
        // both branches of the dielectric interface to be present.
        return mean>lower && mean<1.01+5*se && se<.02 && displaced>n/12 && displaced<9*n/10 && wrong==0 &&
            (mask?cross==0:cross>n/20);
    }

    public static void main(String[] args) {
        boolean ok=run("air",0,113,10,.28f,false,false,.7);
        ok&=run("water",3,83,2,.70f,false,false,.82);
        ok&=run("horizon",3,71,2,.61f,false,false,.48);
        ok&=run("seam",3,83,2,.70f,true,false,.78);
        ok&=run("masked",3,83,2,.70f,true,true,.78);
        if(!ok) throw new AssertionError("Mapped interface lost energy or spatial support");
        System.out.println("PASS mapped chart transmission, normal, and seam budget");
    }
}
