import dev.spectralgi.BlockMaterial;
import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

import static dev.spectralgi.api.RayBatch.*;

/** A sparse, masked atlas source vs. a geometrically small lamp with the
 * same radiance and area. Checks the integrand, shadow ray, forward area
 * sampling and reverse solid-angle density independently of reconstruction. */
public final class SpriteLampTest {
    private static final int N=16384;
    private static final Vec3 VIEW=new Vec3(0,1,0), DOWN=new Vec3(0,-1,0), UP=new Vec3(0,1,0);
    private static final boolean REPORT=Boolean.getBoolean("reportOnly");
    private static final int RUNS=Integer.getInteger("passes",4);

    private static ByteBuffer buffer(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    private static void check(boolean valid,String label) {
        if(!REPORT && !valid) throw new AssertionError(label);
    }

    // A 2 x 2 white source, optional opaque wooden strip and a receiver.
    private static SceneSnapshot scene(boolean small, boolean wood) {
        var s=new SceneSnapshot();
        float[] c=s.camera;
        c[1]=1; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.5f; c[13]=1; c[15]=c[18]=-1; c[23]=64; c[27]=c[29]=1;
        s.atlasW=32; s.atlasH=s.atlasUvRows=16;
        s.atlas=buffer(32*16*4);
        for(int j=0;j<16;j++) for(int i=0;i<32;i++) {
            boolean strip=(i==7 || i==8);
            int color=i>=16 ? 0xffa8a8a8 : strip && (j==7 || j==8) ? -1 :
                      strip && j>8 && wood ? 0xff517d9e : 0;
            s.atlas.putInt(color);
        }
        s.atlas.flip();
        var q=buffer(200);
        for(int i=0;i<4;i++) q.putFloat(i<2?-2:2).putFloat(0).putFloat(i==1 || i==2?2:-2)
                .putFloat(.75f).putFloat(.5f).putInt(-1);
        q.putInt(0);
        float size=small?.125f:1;
        for(int i=0;i<4;i++) {
            float x=i==1 || i==2?1:0, z=i<2?0:1;
            q.putFloat((x-.5f)*size).putFloat(2).putFloat((z-.5f)*size)
                    .putFloat(small?.25f:x/2).putFloat(small?.5f:z).putInt(0xffffff);
        }
        q.putInt(small?5|(128<<8):BlockMaterial.vanilla("torch",true));
        s.sections.add(new SceneSnapshot.Section(0,0,0,2,q.flip()));
        return s;
    }

    private static double measure(boolean small,boolean wood) {
        var hits=new RayBatch(N);
        var reverse=new RayBatch(N);
        double flux=0,squares=0,error=0;
        int count=0,bad=0,edge=0;
        try(var source=RayScene.open(scene(small,wood))) {
            if(wood) {
                hits.intersect(new Vec3(.02f,1,.21f),UP,550,0,0);
                hits.intersect(new Vec3(.02f,1,.01f),UP,550,0,0);
                source.trace(hits);
                var h=hits.get(0);
                var tip=hits.get(1);
                System.out.printf(Locale.ROOT,"handle L %.9g pdf %.9g, tip L %.9g pdf %.9g%n",
                        h.radiance(),h.lightHitPdf(),tip.radiance(),tip.lightHitPdf());
                check(h.kind()==5 && h.front() && h.radiance()==0 && h.lightHitPdf()==0 &&
                      h.albedo().x()>.1f && tip.radiance()>0 && tip.lightHitPdf()>0,"wood and flame");
            }
            for(int pass=0;pass<RUNS;++pass) {
                hits.clear();
                reverse.clear();
                for(int i=0;i<N;++i) hits.step(VIEW,DOWN,550,pass*N+i,AIR,AIR,DIRECT);
                source.trace(hits);
                int accepted=0;
                for(int i=0;i<N;++i) {
                    var r=hits.get(i);
                    if(r.light()!=Light.EMITTER || !(r.incident()>0)) continue;
                    double sample=(double)r.directScatter()*r.incident()/r.lightPdf();
                    flux+=sample;
                    squares+=sample*sample;
                    reverse.intersect(r.position(),r.lightDirection(),550,0,0);
                    accepted++;
                }
                if(accepted==0) continue;
                source.trace(reverse);
                int k=0;
                for(int i=0;i<N;++i) {
                    var r=hits.get(i);
                    if(r.light()!=Light.EMITTER || !(r.incident()>0)) continue;
                    var end=reverse.get(k++);
                    double a=r.lightPdf(), b=end.lightHitPdf();
                    double rel=Math.abs(a-b)/Math.max(a,b);
                    // OptiX any-hit tests full precision UVs, then the compact
                    // Hit packs two UNORM16 barycentrics for shading. Only
                    // directions within one step of the lit border can
                    // disagree on colour. The PDF must agree even there.
                    double x=r.lightDistance()*r.lightDirection().x();
                    double z=r.lightDistance()*r.lightDirection().z();
                    boolean seam=!small && end.radiance()==0 &&
                        Math.abs(Math.max(Math.abs(x),Math.abs(z))-.0625)<=1./65535+2e-7;
                    if(seam) ++edge;
                    if(end.kind()!=5 || (!(end.radiance()>0) && !seam) || !(rel<2e-5)) {
                        if(++bad<=3) System.out.printf(Locale.ROOT,
                            "seed %d light (%g,%g) reverse %s L %g pdf %g / %g%n",pass*N+i,
                            x,z,end.position(),end.radiance(),a,b);
                    }
                    error=Math.max(error,rel);
                }
                count+=accepted;
            }
        }
        double n=N*(double)RUNS,mean=flux/n,variance=squares/n-mean*mean;
        System.out.printf(Locale.ROOT,"small %b wood %b count %d/%d mean %.9g variance %.9g cv %.7f " +
                "reverse mismatch %d max %.7g UV border %d%n",small,wood,count,(int)n,mean,variance,
                Math.sqrt(variance)/mean,bad,error,edge);
        // The night environment and the emitter each get half the draws.
        check(mean>0 && Double.isFinite(mean) && count>.48*n && count<.52*n && bad==0 &&
              edge<count*.001,"sparse lamp coverage and MIS");
        return mean;
    }

    private static void animation() {
        var s=scene(false,true);
        s.uploadRealtime();
        NativeBridge.render(0,32,32,s.camera,5,4,0);
        long revision=NativeBridge.lightRevision();
        for(int i=0;i<3;++i) {
            // First a disjoint patch, then a new lit texel outside the
            // proposal, then another frame of the same animation.
            NativeBridge.atlasRegion(i==0?20:2,4,1,1,buffer(4).putInt(0,i==2?0:-1));
            NativeBridge.render(0,32,32,s.camera,5,4,0);
            check(NativeBridge.lightRevision()==revision+(i==0?0:1),"atlas invalidation "+i);
        }
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            double physical=measure(true,false);
            double masked=measure(false,false);
            double wood=measure(false,true);
            check(Math.abs(masked/physical-1)<.003 && Math.abs(wood/physical-1)<.003,"radiometry");
            if(!REPORT) {
                animation();
                System.out.println("PASS sparse emissive quads and moving sprite support");
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
