import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.Pigment;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Exercise the spectral pile and wood finishes through the public wavefront API. */
public final class SheenTest {
    static final int N=128,M=256;
    static final RayBatch f=new RayBatch(N*M), r=new RayBatch(N*M);
    static final int MATTE=MaterialTexture.spec(.91f,9,45,255);
    static final int WOOL=MaterialTexture.withSheen(0,1);
    static ByteBuffer data(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String what) { if(!ok) throw new AssertionError(what); }
    static Vec3 opposite(Vec3 a) { return new Vec3(-a.x(),-a.y(),-a.z()); }
    static Vec3 direction(double c,double phi) {
        double t=Math.sqrt(1-c*c);
        return new Vec3((float)(t*Math.cos(phi)),(float)c,(float)(t*Math.sin(phi)));
    }
    static RayScene open(int material,int spec,String stages) {
        return open(material,spec,stages,false,false);
    }
    static RayScene open(int material,int spec,String stages,boolean rough,boolean rotated) {
        var s=new SceneSnapshot();
        s.camera[1]=2; s.camera[4]=-1; s.camera[6]=1; s.camera[11]=-1;
        s.camera[12]=.5f; s.camera[13]=1; s.camera[15]=1; s.camera[17]=1;
        s.camera[18]=-1; s.camera[23]=96; s.camera[27]=1;
        if(rough) s.camera=Environment.from(s.camera).roughDiffuse(true).snapshot();
        if(!stages.isEmpty()) s.camera=GraphicsProgram.compile("spectralgi 1\n"+stages).apply(s.camera);
        s.atlasW=s.atlasH=s.atlasUvRows=s.pbrW=s.pbrH=1;
        s.atlas=data(4).putInt(0,0xffaf6b34);
        s.spec=data(4).putInt(0,spec);
        s.normal=data(4).putInt(0,0xffff8080);
        var q=data(100);
        for(int i=0;i<4;i++) {
            float x=i<2?-4:4, z=i==0||i==3?-4:4;
            q.putFloat(x).putFloat(0).putFloat(z)
                    .putFloat(.5f+(rotated?z:x)*.1f).putFloat(.5f+(rotated?-x:z)*.1f).putInt(-1);
        }
        s.sections.add(new SceneSnapshot.Section(0,0,0,1,q.putInt(material).flip()));
        return RayScene.open(s);
    }

    static void integrate(RayScene scene,float v,float nm,boolean white,boolean wood) {
        Vec3 a=direction(v,0);
        f.clear(); r.clear();
        for(int j=0;j<N;j++) for(int i=0;i<M;i++) {
            double t=(j+.5)/N;
            Vec3 b=direction(t*t,2*Math.PI*(i+.5)/M);
            f.evaluate(a,opposite(a),nm,7,0,0,0,b);
            r.evaluate(b,opposite(b),nm,7,0,0,0,a);
        }
        scene.trace(f); scene.trace(r);
        double energy=0,mass=0,reciprocity=0,density=0;
        for(int i=0;i<f.size();i++) {
            var x=f.get(i);
            var y=r.get(i);
            double t=(i/M+.5)/N,cell=4*Math.PI*t/(N*M);
            check(x.event()==RayBatch.Event.SURFACE && y.event()==x.event(),"miss");
            check((wood ? x.grain()>0 && x.sheen()==0 : x.sheen()>0 && x.grain()==0) &&
                    x.translucency()==0 && x.pdf()>0 && x.weight()>=0,"invalid lobe");
            mass+=x.pdf()*cell;
            energy+=x.weight()*cell;
            double l=x.weight()*v,b=y.weight()*t*t;
            reciprocity=Math.max(reciprocity,Math.abs(l-b)/Math.max(1e-6,l+b));
            density=Math.max(density,Math.abs(x.reversePdf()-y.pdf())/Math.max(.01,y.pdf()));
        }
        f.clear(); r.clear();
        for(int i=0;i<N*M;i++) f.step(a,opposite(a),nm,0x9e3779b9*(i+947),0,0,0);
        scene.trace(f);
        double sampled=0;
        for(int i=0;i<f.size();i++) {
            var x=f.get(i);
            sampled+=x.weight()/f.size();
            if(x.weight()>0) r.evaluate(a,opposite(a),nm,x.seed(),0,0,0,x.direction());
        }
        scene.trace(r);
        for(int i=0,j=0;i<f.size();i++) {
            var x=f.get(i);
            if(x.weight()==0) continue;
            var y=r.get(j++);
            density=Math.max(density,Math.abs(x.pdf()-y.pdf())/Math.max(.01,y.pdf()));
        }
        double accepted=(double)r.size()/f.size();
        System.out.printf(Locale.ROOT,"%.0f nm cos %.4f E %.7f MC %.7f mass %.6f expected %.6f reciprocity %.3g pdf %.3g%n",
                nm,v,energy,sampled,accepted,mass,reciprocity,density);
        check(energy>0 && energy<1.002 && (!white || Math.abs(energy-1)<.002),"furnace");
        check(Math.abs(accepted-mass)<.012 && Math.abs(energy-sampled)<.025,"sampling");
        check(reciprocity<.0004 && density<.0004,"orientation");
    }

    static void marker(int word,int spec,String shader,float expected,boolean thin) {
        try(var scene=open(word,spec,shader)) {
            f.clear();
            Vec3 a=direction(.85f,0);
            f.step(a,opposite(a),550,10,0,0,0);
            scene.trace(f);
            var x=f.get(0);
            check(Math.abs(x.sheen()-expected)<.001 && (x.translucency()>0)==thin,"layer selection");
        }
    }
    static float woodProbe(int word,boolean rotated,boolean rough,String code,float expected,float axis) {
        try(var scene=open(word,MATTE,code,rough,rotated)) {
            f.clear();
            Vec3 v=new Vec3(.6f,.7f,.4f).unit(), l=new Vec3(-.6f,.7f,.4f).unit();
            f.evaluate(v,opposite(v),540,10,0,0,0,l);
            scene.trace(f);
            var x=f.get(0);
            Vec3 t=x.grainAxis();
            check(Math.abs(x.grain()-expected)<.002 && x.sheen()==0 && x.translucency()==0,"fibre fraction");
            check(Math.abs(Math.abs(t.x())-axis)<.002 && Math.abs(t.y())<.002 && (expected>0 || t.dot(t)==0),
                    "unexpected UV direction "+t);
            return x.weight();
        }
    }
    static void wood() {
        int planks=MaterialTexture.withGrain(0,MaterialTexture.GrainAxis.U,.25f);
        int logs=MaterialTexture.withGrain(4,MaterialTexture.GrainAxis.V,.25f);
        float along=woodProbe(planks,false,true,"",.25f,1);
        float rotated=woodProbe(planks,true,true,"",.25f,0);
        float across=woodProbe(logs,false,true,"",.25f,0);
        float manual=woodProbe(0,false,true,"tag=5\ngrain=vec3(.25*step(4,tag),1,0)",.25f,1);
        check(along>1.4*across && Math.abs(rotated-across)<1.e-5 && Math.abs(manual-along)<1.e-5,
                "grain rotation "+along+" / "+across+" vs "+rotated+" / "+manual);
        woodProbe(planks,false,false,"",0,0);
        woodProbe(planks,false,true,"grain=0",0,0);
        woodProbe(planks,false,true,"sheen=value",.25f,1);
        woodProbe(planks,false,true,"grain=vec3(.6,1,1)",.6f,.7071f);
        try(var scene=open(planks,MATTE,"reflectance=1",true,false)) {
            for(float c:new float[]{.045f,.4f,.92f}) integrate(scene,c,540,false,true);
        }
        try(var scene=open(Pigment.OAK.apply(logs),MATTE,"grain=vec3(.8,0,1)",true,false)) {
            for(float nm:new float[]{420,550,680}) integrate(scene,.45f,nm,false,true);
        }
        System.out.printf(Locale.ROOT,"PASS wood finish and UV rotation %.5f / %.5f%n",along,across);
    }

    public static void main(String[] args) {
        wood();
        try(var s=open(WOOL,MATTE,"reflectance=1\n")) {
            for(float v:new float[]{.007f,.08f,.3f,.68f,1}) integrate(s,v,550,true,false);
        }
        try(var s=open(Pigment.OAK.apply(0),MATTE,"tag=7\nsheen=step(6,tag)*.75\n")) {
            for(float nm:new float[]{420,550,680}) integrate(s,.11f,nm,false,false);
        }
        marker(WOOL,MATTE,"",1,false);
        marker(WOOL,MATTE,"sheen=0\n",0,false);
        marker(0,MATTE,"sheen=.67\n",.67f,false);
        marker(WOOL,MaterialTexture.spec(.91f,230,10,255),"sheen=1\n",0,false);
        marker(WOOL,MaterialTexture.spec(.91f,9,122,255),"sheen=1\n",0,true);
        System.out.println("PASS spectral pile response, reciprocity, proposals and channel guards");
    }
}
