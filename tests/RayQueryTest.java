import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.Lens;
import dev.spectralgi.api.RayScene;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.*;
import java.nio.*;
import java.util.Locale;

import static dev.spectralgi.api.RayBatch.*;

/** Exercise external wavefront tracing without a game, loader or renderer singleton. */
public final class RayQueryTest {
    static final Vec3 EYE=new Vec3(0,2,0), DOWN=new Vec3(0,-1,0), UP=new Vec3(0,1,0);
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void sheet(ByteBuffer q,float y,float xmin,float xmax,int word,boolean up) {
        for(int k=0;k<4;k++) {
            int i=up?k:3-k;
            q.putFloat(i<2?xmin:xmax).putFloat(y).putFloat(i==0||i==3?-16:16)
             .putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        q.putInt(word);
    }
    static SceneSnapshot scene() {
        var s=new SceneSnapshot();
        s.camera[1]=2; s.camera[4]=-1; s.camera[6]=1; s.camera[11]=-1;
        s.camera[12]=.5f; s.camera[13]=1.5f;
        s.camera[15]=s.camera[17]=1; s.camera[18]=-1; s.camera[23]=40; s.camera[27]=1;
        s.atlasW=s.atlasH=1;
        s.atlas=buffer(4).putInt(0,0xffc09060);
        var q=buffer(300);
        sheet(q,0,-16,16,0,true);
        sheet(q,1,1,12,1,true);
        sheet(q,.75f,1,12,1,false);
        s.sections.add(new SceneSnapshot.Section(0,0,0,3,q.flip()));
        return s;
    }
    static void near(double v, double expected, double tol, String name) {
        if(!(Math.abs(v-expected)<=tol)) throw new AssertionError(name+" got "+v+" expected "+expected);
    }
    static void check(boolean ok,String what) { if(!ok) throw new AssertionError(what); }
    static void fails(Runnable run) {
        try { run.run(); throw new AssertionError("Expected exception"); }
        catch(RuntimeException good) { }
    }
    static void lens(RayScene r) {
        var lens=new Lens(2,.7f,70,6,22,.5f);
        var batch=new RayBatch(64);
        for(int i=0;i<64;i++) {
            var ray=r.cameraRay(.5f,.5f,lens,(i+.5)/64.,((i*31)%64+.5)/64.);
            check(!ray.origin().equals(EYE),"lens origin");
            near(ray.origin().y(),2,0,"pupil plane");
            r.primary(batch,ray,551,31*i,0);
        }
        r.trace(batch);
        for(int i=0;i<64;i++) {
            var hit=batch.get(i);
            check(hit.event()==Event.SURFACE,"lens hit");
            near(hit.position().x(),0,1e-6,"horizontal focus");
            near(hit.position().z(),0,1e-6,"vertical focus");
        }
        batch.clear();
        r.primary(batch,new Lens.Ray(new Vec3(0,1.95f,0),DOWN),551,31,0);
        fails(()->r.trace(batch)); // the centre medium is invalid outside the lens plane
        batch.clear();
        r.primary(batch,DOWN,551,31,0);
        r.trace(batch);
        near(batch.get(0).distance(),2,1e-6,"pinhole recovery");
    }

    static void geometry(RayScene r) {
        Vec3 eye=new Vec3(4,2,0);
        check(r.eye().equals(EYE) && r.direction(.5f,.5f).equals(DOWN),"pinhole");
        var b=new RayBatch(20);
        r.trace(b);
        b.intersect(EYE,DOWN,555,0,LOOK);
        b.intersect(EYE,DOWN,555,1.99f,LOOK);
        b.step(EYE,UP,555,43,CAMERA_MEDIUM,0,LOOK);
        b.step(eye,DOWN,555,43,0,0,TRANSMIT|LOOK);
        b.step(eye,DOWN,555,43,0,0,REFLECT|LOOK);
        b.mediumAt(new Vec3(4,.85f,0));
        b.visibility(EYE,DOWN,555,3,0,0,0,0);
        b.visibility(EYE,DOWN,555,.5f,0,0,0,0);
        b.visibility(eye,DOWN,555,1.5f,0,0,0,0);
        b.step(new Vec3(4,.85f,0),new Vec3(1,.25f,0),555,42,1,0,TRANSMIT);
        b.step(eye,DOWN,440,42,0,0,REFLECT);
        b.step(eye,DOWN,660,42,0,0,REFLECT);
        fails(()->b.get(0));
        r.trace(b);
        Result floor=b.get(0), sky=b.get(2), t=b.get(3), f=b.get(4);
        check(floor.event()==Event.SURFACE && floor.kind()==0 && floor.front() &&
                floor.instance()>=0 && floor.quad()==0 && floor.albedo().z()>floor.albedo().x(),"floor");
        near(floor.geometricNormal().dot(UP),1,1e-6,"normal");
        near(floor.distance(),2,1e-6,"distance");
        check(b.get(1).event()==Event.MISS && b.get(1).radiance()==0,"finite ray miss");
        // At the zenith the lat-long density is zero. The disc is a separate strategy.
        check(sky.event()==Event.SKY && sky.radiance()>0 && sky.keyRadiance()>0 &&
                sky.keyHitPdf()>0 && sky.lightHitPdf()==0 && sky.observer().z()<0,"signed sky and key");
        check(t.event()==Event.BOUNDARY && t.delta() && !t.reflected() && t.medium()==1 &&
                t.outer()==0 && t.front() && f.reflected() && f.medium()==0 && f.delta(),"glass entry");
        near(t.distance(),1,1e-6,"entry distance");
        double ratio=(1-t.eta())/(1+t.eta()), F=ratio*ratio;
        near(t.fresnel(),F,1e-6,"Fresnel");
        near(t.weight()/t.eta()/t.eta()+f.weight(),1,1e-6,"power conservation");
        near(t.pdf()+f.pdf(),1,1e-6,"discrete mass");
        check(b.get(5).event()==Event.MEDIUM && b.get(5).medium()==1,"inside glass");
        for(int i=6;i<=8;i++) {
            check(b.get(i).event()==Event.SHADOW,"shadow");
            near(b.get(i).segment(),i==7?1:0,1e-6,"straight visibility");
        }
        near(b.get(9).weight(),0,0,"impossible TIR transmission");
        near(b.get(9).fresnel(),1,1e-6,"TIR reflectance");
        check(b.get(10).fresnel()>b.get(11).fresnel(),"spectral dispersion");
        var branch=new RayBatch(2);
        branch.branch(t,REFLECT);
        branch.branch(f,TRANSMIT);
        r.trace(branch);
        near(branch.get(0).weight(),f.weight(),0,"replayed reflection");
        near(branch.get(1).weight(),t.weight(),0,"replayed transmission");
        check(branch.get(1).direction().equals(t.direction()) && branch.get(1).medium()==1,"branch medium");
        check(branch.get(1).incoming().equals(DOWN),"incoming direction");
        fails(()->branch.branch(floor,REFLECT));
        var next=new RayBatch(2);
        next.follow(t,TRANSMIT); next.follow(f,0);
        fails(()->next.follow(t,0));
        r.trace(next);
        Result exit=next.get(0);
        check(exit.event()==Event.BOUNDARY && !exit.front() && exit.medium()==0 && exit.look() &&
              next.get(1).event()==Event.SKY,"glass exit");
        near(exit.weight()*t.weight(),(1-F)*(1-F),1e-5,"slab eta cancellation");
        near(exit.direction().dot(DOWN),1,1e-6,"exit direction");
        b.clear();
        fails(floor::position);
        fails(()->b.step(EYE,DOWN,555,0,0,0,REFLECT|TRANSMIT));
        b.intersect(EYE,DOWN,Float.NaN,0,0);
        fails(()->r.trace(b));
        b.clear();
        b.step(EYE,new Vec3(0,0,0),450,41,0,0,0);
        fails(()->r.trace(b));
        System.out.printf(Locale.ROOT,"Glass F %.7f slab T %.7f%n", F, (1-F)*(1-F));
    }

    static void replay(RayScene r) {
        var source=new RayBatch(5);
        var target=new RayBatch(1);
        var ray=r.cameraRay(.5f,.5f,new Lens(2,1.8f,36,5,0,1),.75,.35);
        r.primary(source,ray,546.25f,147,DIRECT|SOLAR|REFLECT);
        source.intersect(EYE,DOWN,550,0,0);
        source.step(new Vec3(4,2,0),DOWN,550,9,AIR,AIR,REFLECT);
        r.trace(source);
        Result a=source.get(0);
        check(a.event()==Event.SURFACE && a.lightPdf()>0,"replay source");
        int seed=a.seed();
        float segment=a.segment(),weight=a.weight();
        Vec3 position=a.position(), incoming=a.incoming();
        fails(()->target.evaluate(source.get(1),UP)); // geometry alone has no walk
        fails(()->target.evaluate(source.get(2),UP)); // delta
        fails(()->target.evaluate(a,null));
        check(target.size()==0,"failed replay appended a ray");
        target.evaluate(a,UP);
        fails(()->target.evaluate(a,UP));
        // Two more requests in the source batch share the same backing buffer.
        int first=source.evaluate(a,UP);
        int second=source.evaluate(a,new Vec3(.6f,.8f,0));
        check(a.seed()==seed && a.incoming().equals(incoming) && a.weight()==weight,"mutated source");
        java.util.Arrays.fill(r.camera(),Float.NaN);
        r.trace(source);
        fails(()->new RayBatch(1).evaluate(a,UP));
        check(source.get(0).seed()==seed && source.get(0).weight()==weight,"overwrote original input");
        float scatter=source.get(first).scatter();
        check(scatter>0 && source.get(second).direction().x()>.59f,"outgoing directions");
        source.clear();
        r.trace(target); // the copied input survives the source buffer's reuse
        Result b=target.get(0);
        check(b.look() && b.nm()==546.25f && b.incoming().equals(incoming) && b.position().equals(position)
                && b.scatter()==scatter && b.weight()==scatter && b.segment()==segment,"replayed camera ray");
        check(b.light()==Light.NONE && b.lightPdf()==0,"duplicate direct sample");
    }

    static void scatter(RayScene r) {
        int count=16384;
        var b=new RayBatch(2*count);
        var e=new RayBatch(count);
        for(int i=0;i<count;i++) {
            int seed=(i+129)*0x9e3779b9;
            float l=360+470*(i+.5f)/count;
            b.step(EYE,DOWN,l,seed,0,0,0);
            b.step(EYE,DOWN,l,seed,0,0,DIRECT);
        }
        r.trace(b);
        int lights=0, samples=0;
        float worst=0;
        for(int i=0;i<count;i++) {
            Result a=b.get(2*i), c=b.get(2*i+1);
            check(a.event()==Event.SURFACE && a.direction().equals(c.direction()) && a.seed()==c.seed() &&
                    a.weight()==c.weight() && a.lightPdf()==0, "NEE changed continuation");
            check((c.lightPdf()==0)==(c.light()==Light.NONE),"light id");
            check(c.incident()>=0 && c.lightPdf()>=0 && c.directScatterPdf()>=0 && c.directScatter()>=0,
                    "negative or non-finite NEE");
            if(c.lightPdf()>0 && c.incident()*c.directScatter()>0) lights++;
            if(a.weight()>0) {
                samples++;
                near(a.weight()*a.pdf(),a.scatter(),1e-5,"scattering pdf");
                check(a.reversePdf()>0 && a.origin().y()>0,"positive reverse density and surface offset");
            }
            e.evaluate(EYE,DOWN,a.nm(),(i+129)*0x9e3779b9,0,0,0,a.weight()>0?a.direction():UP);
        }
        r.trace(e);
        for(int i=0;i<count;i++) {
            Result a=b.get(2*i), m=e.get(i);
            if(a.weight()>0) {
                near(m.weight(),m.scatter(),0,"evaluation");
                worst=Math.max(worst, Math.abs(m.pdf()-a.pdf())+Math.abs(m.weight()-a.scatter()));
            }
        }
        System.out.printf(Locale.ROOT,"Sample/eval %d valid, %d live NEE, max |df|+|dp| %.8f%n",samples,lights,worst);
        check(worst<.00002 && samples>count*.9 && lights>count*.25,"BSDF sample/evaluate consistency");
    }
    static void guided(RayScene r,int medium) {
        // A camera in a clear medium looking down at a matte surface. A
        // vertical sun concentrates the guided density around the zenith.
        int n=32768;
        var paths=new RayBatch(2*n);
        var check=new RayBatch(2*n);
        for(int i=0;i<n;i++) {
            int seed=(i+1610)*0x9e3779b9;
            paths.step(EYE,DOWN,550,seed,medium,0,DIRECT);
            paths.step(EYE,DOWN,550,seed,medium,0,DIRECT|SOLAR);
        }
        r.trace(paths);
        double plain=0,solar=0;
        int concentrated=0;
        for(int i=0;i<n;i++) {
            Result a=paths.get(2*i), b=paths.get(2*i+1);
            near(a.ordinaryPdf(),a.pdf(),0,"plain pdf");
            near(a.lightPdf(),b.lightPdf(),0,"NEE dimensions");
            near(a.incident(),b.incident(),0,"incident radiance");
            plain+=a.segment()*a.weight()/n;
            solar+=b.segment()*b.weight()/n;
            if(b.pdf()>5*b.ordinaryPdf() && b.pdf()>100) concentrated++;
            int seed=(i+1610)*0x9e3779b9;
            check.evaluate(EYE,DOWN,550,seed,medium,0,SOLAR,b.weight()>0?b.direction():UP);
            check.evaluate(b,b.lightPdf()>0?b.lightDirection():UP);
        }
        r.trace(check);
        double largest=0;
        for(int i=0;i<n;i++) {
            Result b=paths.get(2*i+1),c=check.get(2*i),d=check.get(2*i+1);
            if(b.weight()>0) {
                near(b.weight()*b.pdf(),b.scatter(),1e-4,"guided weight");
                largest=Math.max(largest,Math.abs(c.pdf()-b.pdf())/Math.max(.01,c.pdf()));
            }
            if(b.lightPdf()>0)
                largest=Math.max(largest,Math.abs(d.pdf()-b.directScatterPdf())/Math.max(.01,d.pdf()));
        }
        System.out.printf(Locale.ROOT,"Medium %d BSDF %.7f guided %.7f, focused %d, density error %.6f%n",
                medium,plain,solar,concentrated,largest);
        check(concentrated>n*.2 && largest<.02,"guided PDF consistency");
        near(solar,plain,.02*plain,"guided integral");
    }

    static void packets(RayScene scene) {
        var packets=scene.wavelengths();
        float[] l=new float[4], weight=new float[4], rotated=new float[4];
        fails(()->packets.sample(1,l,weight));
        fails(()->packets.sample(.5,weight,weight));
        double[] sum=new double[470];
        int n=1<<22;
        for(int i=0;i<n;i++) {
            double u=(i+.5)*0x1.0p-24;
            packets.sample(u,l,weight);
            for(int k=0;k<4;k++) {
                if(!(l[k]>=360 && l[k]<830 && weight[k]>0)) throw new AssertionError("packet support");
                sum[(int)l[k]-360]+=weight[k];
            }
            if((i&2047)==0) {
                packets.sample(u+.25,rotated,weight);
                for(int k=0;k<4;k++) near(rotated[k],l[(k+1)&3],0,"packet rotation");
            }
        }
        double error=0;
        for(double bin:sum) error=Math.max(error,Math.abs(bin/n-1));
        System.out.printf(Locale.ROOT,"Integrated wavelength mass max error %.9f%n",error);
        check(error<3e-7,"packet measures");
    }

    // A full-opacity neutral filter returns the uncapped linear texel.
    static void grayscale() {
        var s=scene();
        s.sections.clear();
        s.atlasW=256;
        s.atlasUvRows=1;
        s.atlas=buffer(256*4);
        var q=buffer(100);
        for(int k=0;k<4;k++) q.putFloat(k<2?0:16).putFloat(0).putFloat(k==0||k==3?0:16)
                .putFloat(k<2?0:1).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0,0,0,1,q.putInt(7).flip()));
        var rays=new RayBatch(256);
        for(int i=0;i<256;i++) {
            s.atlas.putInt(i*4,0xff000000|i*0x010101);
            rays.intersect(new Vec3((i+.5f)/16,2,8),DOWN,555,0,LOOK);
        }
        double worst=0;
        try(var r=RayScene.open(s)) {
            r.trace(rays);
            for(int i=0;i<256;i++) {
                var hit=rays.get(i);
                check(hit.kind()==7,"expected neutral filter");
                double x=i/255., linear=x<=.04045?x/12.92:Math.pow((x+.055)/1.055,2.4);
                worst=Math.max(worst,Math.abs(hit.albedo().y()-linear));
            }
        }
        System.out.printf(Locale.ROOT,"GPU sRGB ramp: worst %.9g%n",worst);
        near(worst,0,6e-7,"sRGB to linear");
    }

    static void filters() {
        var s=scene();
        s.sections.clear();
        // Neutral tint makes the filter wavelength-independent, so the
        // expected value follows directly from alpha and Fresnel.
        s.atlas.putInt(0,0x80777777);
        ByteBuffer q=buffer(500);
        sheet(q,1.75f,-12,12,7,true);
        sheet(q,1.25f,-12,12,7,false);
        sheet(q,.75f,-12,12,7,true);
        sheet(q,.25f,0,12,0,true);
        sheet(q,.25f,-12,0,1,true);
        s.sections.add(new SceneSnapshot.Section(0,0,0,5,q.flip()));
        try(var r=RayScene.open(s)) {
            double gray=Math.pow((119./255+.055)/1.055,2.4);
            double scale=(1-Math.pow(.45/2.45,2))*(127./255+128./255*gray);
            var b=new RayBatch(20);
            for(float x:new float[]{-4,4}) for(float nm:new float[]{440,670})
                for(int n=0;n<=4;n++) b.visibility(new Vec3(x,2,0),DOWN,nm,Math.max(.125f,.5f*n),93,0,0,0);
            r.trace(b);
            for(int i=0;i<b.size();i++) {
                int n=i%5;
                near(b.get(i).segment(),n==4?0:Math.pow(scale,n),1e-5,"layered film "+n);
            }
        }
    }

    static void fog(RayScene clear) {
        RayScene.Options opt=new RayScene.Options(true,true,true,.55f,8,8,.62f,.012f);
        var snapshot=scene();
        snapshot.camera=GraphicsProgram.compile("spectralgi 1\nsensor=value*.5\nwavelength=exp(-pow((lambda-538)/3,2))\n").apply(snapshot.camera);
        int count=32768, volumes=0;
        double T=0;
        var b=new RayBatch(2*count);
        var other=new RayBatch(2);
        other.step(EYE,DOWN,555,12,0,0,0);
        clear.trace(other);
        float sensor=other.get(0).observer().y();
        RayScene mist=RayScene.open(snapshot,opt);
        try(mist) {
            packets(mist);
            for(int i=0;i<count;i++) {
                int seed=(i+109)*0x9e3779b9;
                b.visibility(EYE,DOWN,555,1.5f,seed,0,0,0);
                b.step(EYE,DOWN,555,seed,0,0,0);
            }
            mist.trace(b);
            var replay=new RayBatch(16);
            float[] distance=new float[replay.capacity()];
            for(int i=0;i<count;i++) {
                T+=b.get(2*i).segment()/count;
                var h=b.get(2*i+1);
                if(h.event()==Event.VOLUME) {
                    volumes++;
                    if(replay.size()<replay.capacity()) distance[replay.evaluate(h,UP)]=h.distance();
                    near(h.phaseG(),.62,1e-6,"phase");
                    check(h.distance()>=0 && h.distance()<2 && h.weight()>0 && h.pdf()>0,"volume");
                } else check(h.event()==Event.SURFACE,"fog escape to floor");
            }
            check(replay.size()==replay.capacity(),"volume replays");
            fails(()->clear.trace(replay));
            mist.trace(replay);
            for(int i=0;i<replay.size();i++) {
                Result h=replay.get(i);
                check(h.event()==Event.VOLUME && h.distance()==distance[i] && h.scatter()>0,"replayed free flight");
            }
            replay.clear();
            replay.evaluate(other.get(0),UP);
            fails(()->replay.evaluate(b.get(1),UP));
            clear.trace(replay);
            double free=(double)volumes/count;
            System.out.printf(Locale.ROOT,"Fog T(1.5) %.6f vs %.6f, collision(2) %.6f vs %.6f%n",
                    T,Math.exp(-.55*1.5),free,1-Math.exp(-.55*2));
            near(T,Math.exp(-.55*1.5),.014,"Beer-Lambert");
            near(free,1-Math.exp(-.55*2),.014,"free flight");
            near(b.get(0).observer().y(),.5*sensor,1e-6,"custom sensor");
            clear.trace(other);
            near(other.get(0).observer().y(),sensor,1e-7,"scene isolation");
        }
        mist.close();
        fails(()->mist.trace(other));
        clear.trace(other);
        check(other.get(0).event()==Event.SURFACE,"clear scene after closing mist");
    }
    static void gradedLamp(boolean blackCorner) {
        // Same UV at every corner: a reverse lookup in atlas space would
        // be ambiguous. Probe the sampled emitter point independently.
        var s=scene();
        s.sections.clear();
        s.atlas=buffer(4).putInt(0,-1);
        s.camera[1]=.45f;
        s.camera[17]=0;
        var q=buffer(200);
        sheet(q,0,-1,1,0,true);
        int[] tint={blackCorner?0xff000000:-1,0xff1bb250,0xffd72390,0xfff2ed98};
        for(int i=0;i<4;i++) {
            int k=3-i;
            q.putFloat(k<2?-1:1).putFloat(1).putFloat(k==0||k==3?-1:1)
             .putFloat(.5f).putFloat(.5f).putInt(tint[i]);
        }
        q.putInt(5|(200<<8));
        s.sections.add(new SceneSnapshot.Section(0,0,0,2,q.flip()));
        try(var r=RayScene.open(s)) {
            final int n=1024;
            var direct=new RayBatch(n);
            var reverse=new RayBatch(n);
            var origin=new Vec3(0,.45f,0);
            for(int i=0;i<n;i++) direct.step(origin,DOWN,450+40*(i%5),(i+913)*0x9e3779b9,0,0,DIRECT);
            r.trace(direct);
            int count=0;
            int[] indices=new int[n];
            for(int i=0;i<n;i++) {
                var a=direct.get(i);
                if(a.light()!=Light.EMITTER) continue;
                indices[count++]=i;
                var d=a.lightDirection();
                // Start just off the floor, still on the exact line to the light.
                reverse.step(new Vec3(.001f*d.x(),.001f*d.y(),.001f*d.z()),d,450+40*(i%5),i+1,0,0,LOOK);
            }
            check(count>32,"graded lamp missing from light proposal");
            r.trace(reverse);
            double err=0,total=0;
            for(int i=0;i<count;i++) {
                var hit=reverse.get(i);
                check(hit.kind()==5 && hit.front(),"missed sampled lamp");
                err+=Math.abs(hit.radiance()-direct.get(indices[i]).incident());
                total+=hit.radiance();
            }
            // Ray hits carry two 16-bit barycentric coordinates.
            check(total>0 && err<.0001*total,"graded radiance mismatch "+err+"/"+total);
        }
    }
    static void lampArea() {
        // Both triangles must see the area of the whole face. The two
        // diagonally opposed corners define a skew, non-planar quad.
        for(int word:new int[]{5|(24<<8),5|(1<<18)|(6<<19)}) {
            var s=scene();
            s.sections.clear();
            s.atlas=buffer(4).putInt(0,-1);
            var q=buffer(100);
            for(float[] v:new float[][]{{-2,0,-1},{-1,0,1},{1,0,1},{2,1,-1}})
                q.putFloat(v[0]).putFloat(v[1]).putFloat(v[2]).putFloat(.5f).putFloat(.5f).putInt(-1);
            q.putInt(word);
            s.sections.add(new SceneSnapshot.Section(0,0,0,1,q.flip()));
            try(var r=RayScene.open(s)) {
                var batch=new RayBatch(2);
                batch.step(new Vec3(-.5f,2,.5f),DOWN,550,41,0,0,LOOK);
                batch.step(new Vec3(.5f,2,-.5f),DOWN,550,47,0,0,LOOK);
                r.trace(batch);
                for(int i=0;i<2;i++) {
                    var hit=batch.get(i);
                    check(hit.front() && hit.kind()==5 && hit.radiance()>0,"skew lamp "+word);
                    near(hit.area(),2+.5*Math.sqrt(77),1e-5,"two triangles, lamp "+word);
                }
            }
        }
    }
    static void splitLamp() {
        var s=scene();
        s.sections.clear();
        s.atlas=buffer(4).putInt(0,-1);
        s.originX=8388608+512;
        s.originZ=-8388608-32;
        var q=buffer(100);
        sheet(q,.5f,-4,4,5|(24<<8),true);
        // Section keys stay absolute when the ray coordinates move.
        s.sections.add(new SceneSnapshot.Section((int)(s.originX/16),0,(int)(s.originZ/16),1,q.flip()));
        s.camera=GraphicsProgram.compile("""
                spectralgi 1
                let lamp = source.z*step(.99,normal.y)*step(.49,position.y)*step(4062,position.z)
                let blue = 1-step(520,lambda)
                illuminant = lamp*mix(blue,1-blue,step(512,position.x))
                """).apply(s.camera);
        try(var r=RayScene.open(s)) {
            var b=new RayBatch(4);
            for(int x:new int[]{-1,1}) for(float nm:new float[]{470,610})
                b.step(new Vec3(x,2,-1),DOWN,nm,33,0,0,LOOK);
            r.trace(b);
            for(int k=0;k<4;k++) {
                check(b.get(k).front() && b.get(k).kind()==5,"lamp surface "+k+" "+b.get(k).event());
                near(b.get(k).radiance(),k==0 || k==3?6:0,1e-5,"spatial lamp "+k);
            }
        }
    }
    public static void main(String[] args) {
        fails(()->new RayBatch(0));
        fails(()->new RayBatch(MAX_RAYS+1));
        try(var r=RayScene.open(scene())) {
            check(r.probeEyeMedium() == AIR, "Open eye in air");
            packets(r);
            geometry(r);
            replay(r);
            lens(r);
            scatter(r);
            guided(r,3);
            guided(r,1);
            fog(r);
        }
        var moved = scene();
        moved.camera[0] = 4;
        moved.camera[1] = .85f;
        try (var inside = RayScene.open(moved)) {
            check(inside.probeEyeMedium() == 1 && moved.cameraMedium == AIR, "Probe modified the capture");
        }
        moved.cameraMedium = 0;
        moved.camera[19] = 1;
        try (var legacy = RayScene.open(moved)) {
            check(legacy.cameraMedium() == 3 && legacy.camera()[19] == 1, "camera without packed medium");
        }
        moved.cameraMedium = 6;
        try (var ice = RayScene.open(moved)) {
            check(ice.cameraMedium() == 6 && ice.camera()[19] == 0 && moved.camera[19] == 1,
                    "explicit medium and immutable source");
        }
        filters();
        grayscale();
        splitLamp();
        lampArea();
        gradedLamp(false);
        gradedLamp(true);
        System.out.println("PASS spectral ray queries");
    }
}
