import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Cross a homogeneous slab in both directions using the public ray API.
 * The centre is farther from each side wall than the spatial support. */
public final class SlabTest {
    static final int SNOW=1, PACKED=3, ICE=4;
    static final RayBatch BATCH=new RayBatch(65536);
    static final Vec3 UP=new Vec3(0,1,0),DOWN=new Vec3(0,-1,0);
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String label) { if(!ok) throw new AssertionError(label); }
    static void tile(ByteBuffer q,int profile,int side,float[] lo,float[] size) {
        int n=side/2,u=(n+1)%3,v=(n+2)%3;
        for(int k=0;k<4;k++) {
            int i=(side&1)==0?(4-k)&3:k;
            float[] x=lo.clone();
            if(i==1 || i==2) x[u]+=size[u];
            if(i>=2) x[v]+=size[v];
            if((side&1)!=0) x[n]+=size[n];
            q.putFloat(x[0]).putFloat(x[1]).putFloat(x[2]).putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        q.putInt(9|profile<<8);
    }
    static SceneSnapshot box(int profile,float thickness,float amount,int omit,boolean tiled) {
        SceneSnapshot s=new SceneSnapshot();
        float[] c=s.camera;
        c[0]=c[2]=8; c[1]=11; c[4]=-1; c[6]=c[11]=1; c[12]=.2f; c[13]=1; c[23]=20;
        s.camera=Environment.from(c).sun(0,1,0,1,0).subsurface(amount).snapshot();
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=bytes(4).putInt(0,-1);
        ByteBuffer q=bytes(4800);
        int length=tiled?4:1;
        int[] count={length,1,length};
        float[] size={4f/length,thickness,4f/length};
        for(int side=0;side<6;side++) if(side!=omit) {
            int n=side/2,u=(n+1)%3,v=(n+2)%3;
            for(int a=0;a<count[u];a++) for(int b=0;b<count[v];b++) {
                float[] lo={6,8,6};
                lo[u]+=a*size[u];
                lo[v]+=b*size[v];
                if((side&1)!=0) lo[n]+=(count[n]-1)*size[n];
                tile(q,profile,side,lo,size);
            }
        }
        s.sections.add(new SceneSnapshot.Section(0,0,0,q.position()/100,q.flip()));
        return s;
    }
    // Start with the published attenuation and absorption (inverse metres).
    static double predicted(int profile,float nm,float thickness) {
        double gamma,scatter;
        if(profile==SNOW) {
            check(nm==470,"snow wavelength");
            gamma=5; scatter=144;
        } else if(profile==ICE && nm==650) {
            // Deep-layer measurements end at 600 nm. Preserve S there and
            // continue absorption by the observed upper-layer ratio.
            scatter=2.653*2.653/(4*.1200)-.1200;
            double absorption=.1200*(.2920/.1201);
            gamma=2*Math.sqrt(absorption*(absorption+scatter));
        } else {
            check(nm==450 || (profile==PACKED && nm==650),"ice wavelength");
            gamma=nm==650?4.410:profile==ICE?.922:1.040;
            double absorption=nm==650?.2920:profile==ICE?.0145:.0163;
            scatter=gamma*gamma/(4*absorption)-absorption;
        }
        return gamma/(gamma+scatter*Math.sinh(gamma*thickness));
    }
    static double measure(RayScene scene,int profile,float height,float nm,boolean above,int runs) {
        double sum=0,rank=0,radius=0;
        Vec3 eye=new Vec3(8.015625f,above?11:6,7.96875f),d=above?DOWN:UP;
        for(int j=0;j<runs;j++) {
            BATCH.clear();
            for(int i=0;i<BATCH.capacity();i++)
                BATCH.evaluate(eye,d,nm,197+(j*BATCH.capacity()+i)*0x9e3779b9,0,0,0,d);
            scene.trace(BATCH);
            for(int i=0;i<BATCH.size();i++) {
                var hit=BATCH.get(i);
                check(hit.event()==RayBatch.Event.SURFACE && hit.kind()==9,"entry");
                if(hit.weight()==0) continue;
                check(hit.weight()>0 && hit.spatial() && hit.geometricNormal().dot(d)>.999f,"exit");
                check(Math.abs(hit.origin().y()-(above?8:8+height))<.002f,"wrong exit face");
                sum+=hit.weight();
                if(nm==450) {
                    double r=Math.hypot(hit.origin().x()-eye.x(),hit.origin().z()-eye.z());
                    radius+=hit.weight()*r;
                    // Independent approximation of the thin blue-ice CDF at 450 nm.
                    double u=Math.expm1(-r/.07556)/Math.expm1(-1/.07556);
                    rank+=hit.weight()*u*(.83+.17*u);
                }
            }
        }
        if(sum>0 && nm==450 && profile==ICE && height==.0625f) {
            System.out.printf(Locale.ROOT,"thin ice far-side rank %.5f radius %.5f%n",rank/sum,radius/sum);
            check(rank/sum>.443 && rank/sum<.486,"thin ice lateral order");
            check(Math.abs(radius/sum-.071)<.012,"thin ice width");
        }
        if(sum>0 && nm==450 && height>=.5f) {
            System.out.printf(Locale.ROOT,"far-side mean radius %.5f%n",radius/sum);
            // Normal-incidence collision walk near 450 nm, independent of the fitted CDF.
            check(Math.abs(radius/sum-(height==1?.54:.393))<.052,"far-side width");
        }
        return Math.PI*sum/(BATCH.capacity()*runs);
    }
    static void checkLayer(boolean tiled,int profile,float height,float amount,float... wavelengths) {
        try(var scene=RayScene.open(box(profile,height,amount,-1,tiled))) {
            for(float nm:wavelengths) {
                // White atlas texels use the ordinary dielectric diffuse
                // ceiling. The two-flux calculation partitions that energy.
                double expected=.90*predicted(profile,nm,height)*amount;
                double front=measure(scene,profile,height,nm,true,3),back=measure(scene,profile,height,nm,false,3);
                System.out.printf(Locale.ROOT,"tiled %b profile %d %.3fm amount %.1f %.0fnm expected %.7f both %.7f %.7f%n",
                        tiled,profile,height,amount,nm,expected,front,back);
                check(Math.abs(front-back)<1.e-6,"reciprocity");
                check(Math.abs(front-expected)<=.052*expected,"spectral partition");
            }
        }
    }
    public static void main(String[] args) {
        try {
            checkLayer(false,SNOW,.125f,1,470);
            checkLayer(false,PACKED,1,1,450,650);
            checkLayer(false,ICE,1,1,450);
            checkLayer(false,ICE,.0625f,1,450,650);
            checkLayer(false,ICE,.5f,.5f,450);
            checkLayer(false,ICE,.5f,0,450);
            checkLayer(true,ICE,.5f,1,450);
            checkLayer(true,PACKED,1,1,450,650);
            for(boolean tiled:new boolean[]{false,true}) try(var open=RayScene.open(box(ICE,.125f,1,0,tiled))) {
                check(measure(open,ICE,.125f,450,true,1)==0,"open shell");
            }
            System.out.println("PASS spectral partition, reverse paths and open shell");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
