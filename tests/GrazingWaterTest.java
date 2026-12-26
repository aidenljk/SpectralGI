import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.Random;

import static dev.spectralgi.api.RayBatch.*;

/** Test the compiled GPU interface separately from temporal reconstruction.
 * Shoot forced pairs at an exposed surface and replay each in reverse. */
public final class GrazingWaterTest {
    static final int COUNT=16384;

    static ByteBuffer buffer(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    static SceneSnapshot sheet(boolean spectral) {
        var s=new SceneSnapshot();
        s.camera[1]=2; s.camera[4]=-1; s.camera[6]=1; s.camera[11]=-1;
        s.camera[12]=.5f; s.camera[13]=1.5f;
        s.camera[15]=s.camera[17]=1; s.camera[18]=13.45f; s.camera[23]=40;
        s.camera=Environment.from(s.camera).wind(.38f,18).waves(true,1.4f)
            .waveSpectrum(spectral).cascades(false).waterGeometry(0).snapshot();
        s.atlasW=s.atlasH=1;
        s.atlas=buffer(4).putInt(0,0xffffffff);
        var q=buffer(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?-15:15).putFloat(0).putFloat(i==0||i==3?-15:15)
            .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(3);
        s.sections.add(new SceneSnapshot.Section(0,0,0,1,q.flip()));
        return s;
    }
    static Vec3 shift(Vec3 p,Vec3 d,float t) {
        return new Vec3(p.x()+d.x()*t,p.y()+d.y()*t,p.z()+d.z()*t);
    }
    static Vec3 flip(Vec3 d) { return new Vec3(-d.x(),-d.y(),-d.z()); }
    static double dist(Vec3 a,Vec3 b) {
        var v=shift(a,b,-1);
        return Math.sqrt(v.dot(v));
    }
    static void check(boolean spectral) {
        var forward=new RayBatch(COUNT*2);
        var reverse=new RayBatch(COUNT*2);
        var rng=new Random(614);
        var cfg=new RayScene.Options(true,true,false,0,64,8,.75f,0);
        try(var world=RayScene.open(sheet(spectral),cfg)) {
            for(int i=0;i<COUNT;i++) {
                var p=new Vec3(12*rng.nextFloat()-6,0,12*rng.nextFloat()-6);
                double a=rng.nextDouble()*2*Math.PI;
                float slope=.009f+.11f*rng.nextFloat();
                var d=new Vec3((float)Math.cos(a),-slope,(float)Math.sin(a)).unit();
                float nm=407+301*rng.nextFloat();
                for(int flag:new int[]{REFLECT,TRANSMIT})
                    forward.step(shift(p,d,-.5f),d,nm,i,AIR,0,flag);
            }
            world.trace(forward);
            int missing=0,back=0;
            for(int i=0;i<COUNT;i++) {
                var r=forward.get(i*2);
                var t=forward.get(i*2+1);
                if(r.event()!=Event.BOUNDARY || t.event()!=Event.BOUNDARY ||
                   r.kind()!=3 || !r.delta() || !t.delta()) throw new AssertionError("missed water");
                if(r.shadingNormal().dot(r.incoming())>0) back++;
                if(!(Math.abs(r.weight()+t.weight()/(t.eta()*t.eta())-1)<1.e-6 &&
                     r.direction().y()>0 && t.direction().y()<0 && r.reflected() &&
                     !t.reflected() && r.medium()==AIR && t.medium()==3)) {
                    missing++;
                    continue;
                }
                reverse.step(shift(r.position(),r.direction(),.125f),flip(r.direction()),r.nm(),i,AIR,0,REFLECT);
                reverse.step(shift(t.position(),t.direction(),.125f),flip(t.direction()),t.nm(),i,3,0,TRANSMIT);
            }
            System.out.printf(Locale.ROOT,"Fourier %s missing %d/%d back-facing %d%n",spectral,missing,COUNT,back);
            if(missing>0 || back<COUNT/100) throw new AssertionError("lost grazing pair or inactive waves");
            world.trace(reverse);
            double rMax=0,tMax=0,fMax=0;
            for(int i=0;i<COUNT*2;i++) {
                var h=reverse.get(i);
                var f=forward.get(i);
                if(h.event()!=Event.BOUNDARY || !(h.weight()>0) || h.medium()!=AIR)
                    throw new AssertionError("reverse support "+i+" "+h.event()+" "+h.weight());
                double err=dist(h.direction(),flip(f.incoming()));
                if((i&1)==0) rMax=Math.max(rMax,err);
                else tMax=Math.max(tMax,err);
                fMax=Math.max(fMax,Math.abs(h.fresnel()-f.fresnel()));
            }
            System.out.printf(Locale.ROOT,"peak reverse error R %.6g T %.6g Fresnel %.6g%n",rMax,tMax,fMax);
            if(!(rMax<.0001 && tMax<.001 && fMax<.003)) throw new AssertionError("reciprocity");
        }
    }
    public static void main(String[] args) {
        check(true);
        check(false);
        System.out.println("PASS GPU grazing water support, power and reciprocity");
    }
}
