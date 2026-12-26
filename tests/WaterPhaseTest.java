import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import static dev.spectralgi.api.RayBatch.*;

/** Water column with a black bottom. Check visibility, tracking, angular
 * transport and the proposal exposed to an external integrator separately. */
public final class WaterPhaseTest {
    static final Vec3 EYE=new Vec3(0,0,0), DOWN=new Vec3(0,-1,0);
    static final int N=MAX_RAYS;
    static final double G=.929963058, DEPTH=80;
    static final int[] NM={400,440,550,610,705};
    static final double[] A={.00663,.00635,.0565,.2644,.704}, B={.0053,.0036,.0014,.0009,.0005};
    static SceneSnapshot column(boolean water,String program) {
        var s=new SceneSnapshot();
        s.camera[4]=-1; s.camera[6]=1; s.camera[11]=-1;
        s.camera[12]=.5f; s.camera[13]=1;
        s.camera[15]=s.camera[17]=1; s.camera[18]=-1; s.camera[23]=160; s.camera[27]=1;
        s.camera=Environment.from(s.camera).naturalWater(water).snapshot();
        if(!program.isEmpty()) s.camera=GraphicsProgram.compile("spectralgi 1\n"+program+"\n").apply(s.camera);
        s.atlasW=s.atlasH=1;
        s.atlas=ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).putInt(0,0xff000000);
        var q=ByteBuffer.allocateDirect(100).order(ByteOrder.nativeOrder());
        for(int i=0;i<4;i++) q.putFloat(i<2?-8:8).putFloat((float)-DEPTH).putFloat(i==0||i==3?-8:8)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0,0,0,1,q.putInt(0).flip()));
        return s;
    }
    static void near(double v,double expected,double tol,String name) {
        if(!(Math.abs(v-expected)<=tol)) throw new AssertionError(name+" "+v+" expected "+expected+" +/- "+tol);
    }
    static double absorption(int i) {
        return A[i]+.008+(.045-.00635-.008)*Math.exp(-.014*(NM[i]-440));
    }
    static void absorption(RayScene r,float load,boolean volumes,double scale) {
        var b=new RayBatch(NM.length*2);
        for(int nm:NM) {
            b.visibility(EYE,DOWN,nm,2,0,3,0,0);
            b.visibility(EYE,DOWN,nm,4,0,3,0,0);
        }
        r.trace(b);
        for(int i=0;i<NM.length;i++) {
            double t=scale*(absorption(i)+(volumes?B[i]+load*550/NM[i]:0));
            near(b.get(2*i).segment(),Math.exp(-2*t),2e-6,"Beer 2m");
            near(b.get(2*i+1).segment(),Math.exp(-4*t),2e-6,"Beer 4m");
        }
    }
    static void check(RayScene scene,int i,float load,double scale,RayBatch b,RayBatch e) {
        int nm=NM[i], collisions=0, backwards=0;
        double ss=B[i]+load*550/nm, m=B[i]/ss;
        double weighted=0, cosine=0, back=0, maxError=0,half=.5*m+.0183126758*(1-m);
        // Only about one in three 400 nm rays in pure water scatters.
        // Keep the same precision target for the nearly symmetric case.
        int batches=load==0?8:1;
        for(int block=0; block<batches; block++) {
            b.clear(); e.clear();
            for(int k=0;k<N;k++) b.step(EYE,DOWN,nm,(block*N+k+1)*0x9e3779b9,3,0,DIRECT);
            scene.trace(b);
            for(int k=0;k<N;k++) {
                var h=b.get(k);
                if(h.event()!=Event.VOLUME) {
                    if(h.event()!=Event.SURFACE || h.naturalWater()) throw new AssertionError("expected tank floor");
                    continue;
                }
                if(!h.naturalWater() || h.fresnel()!=0 || !(h.pdf()>0 && h.weight()>0 && h.scatter()>0))
                    throw new AssertionError("missing water response");
                near(h.phaseG(),(1-m)*G,2e-6,"g");
                near(h.molecularFraction(),m,2e-6,"molecular share");
                near(h.segment(),Math.exp(-absorption(i)*scale*h.distance()),4e-6,"free-flight throughput");
                near(h.pdf()/h.reversePdf(),1,2e-6,"proposal reciprocity");
                near(h.weight()*h.pdf()/h.scatter(),1,2e-6,"phase / proposal");
                double mu=h.direction().dot(DOWN);
                if(mu<0) { backwards++; back+=h.weight(); }
                cosine+=h.weight()*mu;
                weighted+=h.weight();
                e.evaluate(EYE,DOWN,nm,(block*N+k+1)*0x9e3779b9,3,0,0,h.direction());
                collisions++;
            }
            scene.trace(e);
            int j=0;
            for(int k=0;k<N;k++) {
                var h=b.get(k);
                if(h.event()!=Event.VOLUME) continue;
                var result=e.get(j++);
                maxError=Math.max(maxError,Math.abs(result.pdf()/h.pdf()-1));
                maxError=Math.max(maxError,Math.abs(result.weight()/h.scatter()-1));
            }
        }
        double proposal=.0014/(.0014+load);
        System.out.printf(Locale.ROOT,"%dnm %d collisions, weighted mass %.5f cosine %.6f (%.6f) back %.5f (%.5f) replay %.3g%n",
                nm,collisions,weighted/collisions,cosine/collisions,(1-m)*G,back/collisions,half,maxError);
        near((double)collisions/(N*batches),1-Math.exp(-DEPTH*ss*scale),.008,"probability of scattering");
        near((double)backwards/collisions,.5*proposal+.0183126758*(1-proposal),.009,"proposal backscatter");
        near(weighted/collisions,1,.009,"weighted mass");
        near(cosine/collisions,(1-m)*G,.009,"weighted moment");
        near(back/collisions,half,.009,"weighted backscatter");
        near(maxError,0,3e-6,"replay");
    }
    static void hg(boolean enabled,String program,double expected) {
        try(var scene=RayScene.open(column(enabled,program))) {
            var b=new RayBatch(256);
            for(int k=0;k<256;k++) b.step(EYE,DOWN,450,k*57,3,0,0);
            scene.trace(b);
            int hits=0;
            for(int k=0;k<256;k++) {
                var h=b.get(k);
                if(h.event()!=Event.VOLUME) continue;
                near(h.phaseG(),expected,1e-6,"HG");
                near(h.molecularFraction(),0,0,"HG ratio");
                near(h.weight(),1,1e-6,"HG throughput");
                hits++;
            }
            if(hits==0) throw new AssertionError("no scattering");
        }
    }
    public static void main(String[] args) {
        RayBatch b=new RayBatch(N),e=new RayBatch(N);
        try(var r=RayScene.open(column(true,""))) {
            absorption(r,.012f,true,1);
            for(int i=0;i<NM.length;i++) check(r,i,.012f,1,b,e);
        }
        try(var r=RayScene.open(column(true,"water = value * 2"))) {
            absorption(r,.012f,true,2);
            check(r,1,.012f,2,b,e);
        }
        var clear=new RayScene.Options(true,true,true,0,64,8,0,0);
        try(var r=RayScene.open(column(true,""),clear)) {
            absorption(r,0,true,1);
            check(r,0,0,1,b,e);
        }
        var disabled=new RayScene.Options(true,true,false,0,64,8,0,.012f);
        try(var r=RayScene.open(column(true,""),disabled)) { absorption(r,.012f,false,1); }
        hg(false,"",.8);
        hg(true,"phase = -.24",-.24);
        System.out.println("PASS spectral water column, angular sampling, replay and program overrides");
    }
}
