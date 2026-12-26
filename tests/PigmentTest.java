import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.*;
import dev.spectralgi.api.RayBatch.*;
import java.nio.*;
import java.nio.file.*;
import java.util.Locale;

/** Metameric matching under E, measured response under lines and GPU shader dispatch. */
public final class PigmentTest {
    static void near(double v,double expected,double tolerance,String what) {
        if(!(Math.abs(v-expected)<=tolerance)) throw new AssertionError(what+" got "+v+" expected "+expected);
    }
    static void check(boolean ok,String what) { if(!ok) throw new AssertionError(what); }
    static void rejects(Runnable r) {
        try { r.run(); throw new AssertionError("missing rejection"); }
        catch(IllegalArgumentException | IllegalStateException expected) {}
    }
    static void catalogue() {
        int outside=0;
        for(var p:Pigment.values()) {
            check(Pigment.fromCode(p.code())==p,"code "+p);
            for(int word:new int[]{0,4,260,0x109,0x609}) {
                int q=p.apply(word);
                check(Pigment.attached(q)==p && (q&0xffffff)==word && Pigment.GENERIC.apply(q)==word,"material "+word);
            }
            for(int other:new int[]{0x51000002,0x4e000003,0x47c00709,0x50a00005,6,7,8,0x20800000,0x11000004})
                check(Pigment.attached(other)==Pigment.GENERIC && p.apply(other)==other,"reserved "+other);
            if(p==Pigment.GENERIC) continue;
            var rgb=p.referenceRgb();
            if(Math.min(rgb.r(),Math.min(rgb.g(),rgb.b()))<0) outside++;
            for(int i=0;i<=470;i++) {
                double v=p.reflectance(i+360);
                check(v>=0 && v<=1,"unbounded "+p);
                if(i<470) near(p.reflectance(i+360.25),v*.75+p.reflectance(i+361)*.25,1.e-14,"interpolation");
            }
            near(p.reflectance(830),p.reflectance(829.5)*2-p.reflectance(829),1.e-14,"endpoint");
        }
        near(Pigment.OAK.referenceRgb().g(),.1488034833,1e-9,"oak");
        near(Pigment.PETUNIA.referenceRgb().g(),-.0042340538,1e-9,"petunia");
        near(Pigment.PANSY.referenceRgb().b(),-.0544392196,1e-9,"pansy");
        near(Pigment.QUARTZ_SAND.referenceRgb().b(),.3708249509,1e-9,"Beckman data");
        check(outside==2,"signed gamut");
        rejects(()->Pigment.GENERIC.reflectance(565));
        rejects(()->Pigment.PINE.reflectance(Double.NaN));
        rejects(()->Pigment.OAK.reflectance(831));
        rejects(()->Pigment.SNOW.reflectance(359));
        rejects(()->Pigment.fromCode(32));
    }

    static final Vec3 DOWN=new Vec3(0,-1,0), UP=new Vec3(0,1,0);
    static ByteBuffer buffer(int bytes) { return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()); }
    static SceneSnapshot chart(boolean encoded,String stages) {
        var s=new SceneSnapshot();
        s.camera[0]=8; s.camera[1]=8; s.camera[2]=.5f;
        s.camera[4]=-1; s.camera[6]=1; s.camera[11]=-1;
        s.camera[12]=.5f; s.camera[13]=2;
        s.camera[15]=s.camera[17]=1; s.camera[18]=-1; s.camera[23]=96; s.camera[27]=1;
        s.width=128; s.height=64;
        if(stages!=null) s.camera=GraphicsProgram.compile("spectralgi 1\n"+stages).apply(s.camera);
        s.pbrW=s.atlasW=32; s.pbrH=s.atlasH=1;
        s.atlas=buffer(128); s.spec=buffer(128); s.normal=buffer(128);
        var q=buffer(3200);
        for(int j=0;j<32;j++) {
            s.atlas.putInt(0xff779383);
            s.spec.putInt(j==0?0xff00e640:0xff000a40); // iron in column 0
            s.normal.putInt(0xffff8080);
            for(int k=0;k<4;k++) q.putFloat(k<2?j:j+1).putFloat(0).putFloat(k==0||k==3?0:1)
                .putFloat((j+.5f)/32).putFloat(.5f).putInt(-1);
            int material=j==14?0x109:j==1?4:0;
            q.putInt(encoded?Pigment.fromCode(j==0?4:j).apply(material):material);
        }
        s.atlas.flip(); s.normal.flip(); s.spec.flip();
        s.sections.add(new SceneSnapshot.Section(0,0,0,32,q.flip()));
        return s;
    }
    static final int PER_NM=4, N=470*PER_NM+1;
    static float[][] trace(SceneSnapshot scene,boolean enabled,boolean tagged) {
        RayBatch batch=new RayBatch(32*N+32);
        float[][] samples=new float[32][N+1];
        try(RayScene tracer=RayScene.open(scene)) {
            for(int j=0;j<32;j++) {
                var eye=new Vec3(j+.5f,2,.5f);
                for(int i=0;i<N;i++) batch.intersect(eye,DOWN,360+i/(float)PER_NM,3,RayBatch.LOOK);
                batch.evaluate(eye,DOWN,670,43,0,0,RayBatch.LOOK,UP);
            }
            tracer.trace(batch);
            double max=0;
            for(int j=0;j<32;j++) {
                double r=0,g=0,b=0;
                for(int i=0;i<=N;i++) {
                    var h=batch.get(j*(N+1)+i);
                    check(h.event()==Event.SURFACE && h.quad()==j && h.phaseG()==0,"bad intersection "+j);
                    check(h.metal()==(j==0?230:0),"metal ID");
                    check(h.tag()==(tagged?j:0),"wrong tag");
                    check(h.pigment().code()==(enabled?j:0),"wrong pigment at "+j+" event "+i+" got "+h.pigment());
                    if(i==N) { samples[j][i]=h.scatter(); continue; }
                    float v=samples[j][i]=h.reflectance();
                    check(v>=0 && v<=1,"passivity");
                    double k=v*(i==0||i==N-1?.5:1)/PER_NM;
                    var o=StandardObserver.rgb(h.nm());
                    r+=k*o.r();g+=k*o.g();b+=k*o.b();
                }
                var target=batch.get(j*(N+1)).albedo();
                max=Math.max(max,Math.max(Math.abs(r-target.x()),Math.max(Math.abs(g-target.y()),Math.abs(b-target.z()))));
            }
            System.out.printf(Locale.ROOT,"enabled=%b tagged=%b, %d queries, max linear error %.8g%n",enabled,tagged,batch.size(),max);
            near(max,0,.0003,"white balance");
        }
        return samples;
    }
    // A metameric pair of whites. The pack is evaluated by the renderer,
    // while quadrature and the detector are evaluated independently here.
    static void whiteLight(Path program,float[][] measured,float[][] plain) throws Exception {
        var scene=chart(true,null);
        scene.camera=GraphicsProgram.compile(Files.readString(program)+"\nsky=1\nkey=0").apply(scene.camera);
        RayBatch b=new RayBatch(N);
        double[] white=new double[3];
        double[][] flat=new double[32][3],bands=new double[32][3];
        try(var tracer=RayScene.open(scene)) {
            for(int i=0;i<N;i++) b.step(tracer.eye(),UP,360+i/(float)PER_NM,9,0,0,RayBatch.LOOK);
            tracer.trace(b);
            for(int i=0;i<N;i++) {
                var h=b.get(i);
                check(h.event()==Event.SKY && h.radiance()>=0,"sky emission");
                var o=StandardObserver.rgb(h.nm());
                double[] weights={o.r(),o.g(),o.b()};
                // Composite Simpson on each linear CIE interval. Every
                // integer knot falls on a panel boundary (four samples/nm).
                double dx=(i==0 || i==N-1?1:(i&1)==0?2:4)/(3.*PER_NM);
                for(int k=0;k<3;k++) {
                    double w=weights[k]*dx;
                    white[k]+=w*h.radiance();
                    for(int j=1;j<32;j++) {
                        double v=w*(measured[j][i]-plain[j][i]);
                        flat[j][k]+=v;
                        bands[j][k]+=v*h.radiance();
                    }
                }
            }
        }
        double grey=0,peak=0;
        int strongest=0;
        for(int j=1;j<32;j++) for(int k=0;k<3;k++) {
            grey=Math.max(grey,Math.abs(flat[j][k]));
            double diff=Math.abs(bands[j][k]);
            if(diff>peak) { peak=diff; strongest=j; }
        }
        System.out.printf(Locale.ROOT,"Band white %.7f %.7f %.7f, max change under flat %.7f, under bands %.7f (%s)%n",
                white[0],white[1],white[2],grey,peak,Pigment.fromCode(strongest));
        for(double v:white) near(v,1,.000002,"three-band white");
        check(grey<.0003 && peak>.04,"lost metameric contrast");
    }

    static void authored() throws Exception {
        // No texture contribution. Test selection by tag, a non-uniform
        // final word and exact knots on both sides of the measured domain.
        var text="""
                albedo=0
                tag=floor(uv.x*32)
                let paint=curve(lambda,380,5,-.5,.23,.41,.73,.46,.79,1.3,.61,.37)
                reflectance=mix(value,paint,1-step(3,tag))
                """;
        SceneSnapshot s=chart(false,text);
        ByteBuffer q=s.sections.getFirst().quads();
        q.putInt(4*100+96,5|(1<<18)|(8<<19));
        q.putInt(5*100+96,1);
        Path path=Files.createTempFile(Path.of("."),"coating-",".sgscene");
        try {
            s.save(path);
            s=SceneSnapshot.load(path);
        } finally { Files.deleteIfExists(path); }
        var b=new RayBatch(6*N+4);
        double[] knots={-.5,.23,.41,.73,.46,.79,1.3,.61,.37};
        try(var tr=RayScene.open(s)) {
            for(int j=0;j<6;j++) {
                var eye=new Vec3(j+.5f,2,.5f);
                for(int i=0;i<N;i++) b.intersect(eye,DOWN,360+i/(float)PER_NM,3,RayBatch.LOOK);
            }
            var receiver=new Vec3(2.5f,1,.5f);
            int middle=b.evaluate(receiver,DOWN,415,7,0,0,RayBatch.LOOK,UP);
            int peak=b.evaluate(receiver,DOWN,405,7,0,0,RayBatch.LOOK,UP);
            int black=b.evaluate(receiver,DOWN,580,7,0,0,RayBatch.LOOK,UP);
            int lamp=b.evaluate(new Vec3(4.5f,1,.5f),DOWN,405,7,0,0,RayBatch.LOOK,UP);
            tr.trace(b);
            double max=0;
            for(int j=0;j<6;j++) for(int i=0;i<N;i++) {
                var h=b.get(j*N+i);
                check(h.quad()==j,"missing authored material");
                double t=(h.nm()-380)/5., value=0;
                if(t>=0 && t<=knots.length-1 && (j==1 || j==2)) {
                    int k=Math.min((int)t,knots.length-2);
                    value=Math.clamp(knots[k]+(t-k)*(knots[k+1]-knots[k]),0,1);
                }
                max=Math.max(max,Math.abs(h.reflectance()-value));
            }
            double floor=b.get(black).scatter();
            check(floor>0 && b.get(peak).scatter()>b.get(middle).scatter() && b.get(middle).scatter()>floor,"Fresnel floor");
            check(b.get(middle).pdf()>0 && b.get(middle).reversePdf()>0,"lost support");
            check(b.get(lamp).scatter()==0 && b.get(lamp).radiance()>0,"reflecting procedural source");
            near((b.get(middle).scatter()-floor)/(b.get(peak).scatter()-floor),.61/.79,.0001,"intrinsic response");
            System.out.printf(Locale.ROOT,"Authored swatches %d, max %.9g, residual specular %.6g%n",6*N,max,floor);
            near(max,0,.000002,"curve at dielectric/leaf, black, conductor, lamp or glass");
        }
    }

    static void gpu(Path program) throws Exception {
        authored();
        Path file=Files.createTempFile(Path.of("."),"colour-chart-",".sgscene");
        float[][] encoded;
        try {
            chart(true,null).save(file);
            encoded=trace(SceneSnapshot.load(file),true,false);
        } finally { Files.deleteIfExists(file); }
        var pack=trace(chart(false,"tag=floor(uv.x*32)\npigment=tag"),true,true);
        var disabled=trace(chart(true,"pigment=0"),false,false);
        var generic=trace(chart(false,null),false,false);
        if(program!=null) whiteLight(program,encoded,generic);
        double diff=0,contrast=0,scatter=0;
        for(int j=0;j<32;j++) for(int i=0;i<=N;i++) {
            diff=Math.max(diff,Math.abs(encoded[j][i]-pack[j][i]));
            diff=Math.max(diff,Math.abs(disabled[j][i]-generic[j][i]));
            if(j==1 && i<N) contrast=Math.max(contrast,Math.abs(encoded[j][i]-disabled[j][i]));
            if(i==N) scatter=Math.max(scatter,Math.abs(encoded[j][i]-disabled[j][i]));
        }
        System.out.printf(Locale.ROOT,"quad/shader difference %.7g, oak contrast %.5f, 670 nm BSDF contrast %.6f%n",diff,contrast,scatter);
        near(diff,0,1.e-5,"program parity");
        check(contrast>.15 && scatter>.001,"spectrum absent from scatter");

        var rgb=Pigment.OAK.referenceRgb();
        String literal="vec3("+rgb.r()+","+rgb.g()+","+rgb.b()+")";
        var s=chart(false,"albedo="+literal+"\npigment=1");
        var b=new RayBatch(N);
        try(RayScene tracer=RayScene.open(s)) {
            for(int i=0;i<N;i++) b.intersect(new Vec3(2.5f,2,.5f),DOWN,360+i/(float)PER_NM,3,RayBatch.LOOK);
            tracer.trace(b);
            double peak=0;
            for(int i=0;i<N;i++) {
                var h=b.get(i);
                peak=Math.max(peak,Math.abs(h.reflectance()-Pigment.OAK.reflectance(h.nm())));
            }
            System.out.printf(Locale.ROOT,"%d oak measurement comparisons, peak %.8g%n",N,peak);
            near(peak,0,1.e-6,"exact reference");
        }
    }
    public static void main(String[] args) throws Exception {
        catalogue();
        if(!Boolean.getBoolean("cpuOnly")) gpu(args.length==0?null:Path.of(args[0]));
        System.out.println("PASS measured pigments, interpolation and material codes");
    }
}
