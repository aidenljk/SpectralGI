import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Hydrogen absorption in a nearly opaque cloud, above, within and
 * below the slab. A black wall and the open sky sample the same light
 * through the finite camera integral and the cached dome respectively. */
public final class CloudSpectrumTest {
    static final float[] NM={655.6f,656.46f,657.4f};
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean passed,String label) { if(!passed) throw new AssertionError(label); }

    static SceneSnapshot capture(int height,int wall,String program) {
        return capture(height,wall,program,"1");
    }
    static SceneSnapshot capture(int height,int wall,String program,String cloud) {
        var s=new SceneSnapshot();
        float[] c=s.camera;
        c[0]=8; c[1]=height; c[2]=8; c[4]=wall>height?1:-1; c[6]=1; c[11]=c[4];
        c[12]=.23f; c[13]=1; c[23]=512; c[27]=1;
        s.camera=Environment.from(c).sun(.8f,.6f,0,1,0).weather(0,0,0,0)
                .sky(true,2.2f).clouds(true,1,140,100,1).night(0,0).snapshot();
        s.camera=GraphicsProgram.compile("spectralgi 1\ncloud="+cloud+"\n"+program).apply(s.camera);
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=bytes(4).putInt(0,0xff000000);
        ByteBuffer q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?7:9).putFloat(wall&15).putFloat(i==0||i==3?7:9)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.add(new SceneSnapshot.Section(0,wall>>4,0,1,q.putInt(0).flip()));
        return s;
    }

    static double ratio(double[] v) { return 2*v[1]/(v[0]+v[2]); }
    static void probe(int height,int wall,String program) {
        try(var scene=RayScene.open(capture(height,wall,program))) {
            int dy=wall>height?1:-1;
            var b=new RayBatch(9);
            var vertical=new Vec3(0,dy,0);
            var open=new Vec3(.025f,dy,0).unit();
            for(float nm:NM) {
                scene.primary(b,vertical,nm,181,0);
                scene.primary(b,open,nm,181,0);
                b.step(scene.eye(),vertical,nm,181,0,0,RayBatch.LOOK);
            }
            scene.trace(b);
            double[] plate=new double[3],dome=new double[3];
            double transmission=b.get(0).foregroundT();
            for(int i=0;i<3;i++) {
                var a=b.get(3*i);
                var sky=b.get(3*i+1);
                var secondary=b.get(3*i+2);
                check(a.event()==RayBatch.Event.SURFACE && sky.event()==RayBatch.Event.SKY,"target");
                check(secondary.aerialRadiance()==0 && secondary.foregroundT()==1,"secondary transfer");
                check(a.foreground().y()==0 && sky.foreground().y()==0,"daylight left on RGB plate");
                plate[i]=a.aerialRadiance();
                dome[i]=sky.radiance();
                check(plate[i]>.0001 && dome[i]>.0001,"empty spectrum");
            }
            System.out.printf(Locale.ROOT,"height %d transmission %.7f line / continuum finite %.6f dome %.6f%n",
                    height,transmission,ratio(plate),ratio(dome));
            check(transmission<.4,"not enough cloud");
            check(Math.abs(ratio(plate)-.337)<.01,"finite segment lost solar line");
            double expected=program.isEmpty()?.337:1;
            check(Math.abs(ratio(dome)-expected)<.01,"cloud dome or RGB replacement");
        }
    }
    static double ground(float grey,boolean horizon) {
        var s=capture(300,80,"");
        var env=Environment.from(s.camera).clouds(false,0,140,100,1).ground(grey,grey,grey);
        if(horizon) {
            float[] edge=new float[24];
            java.util.Arrays.fill(edge,400f);
            env.landscape(edge);
        }
        s.camera=env.snapshot();
        try(var scene=RayScene.open(s)) {
            var b=new RayBatch(12);
            for(float slope:new float[]{-.99f,-.6f,-.1f,-.001f}) {
                var d=new Vec3(1,slope,.35f).unit();
                for(float nm:NM) b.step(scene.eye(),d,nm,181,0,0,RayBatch.LOOK);
            }
            scene.trace(b);
            double worst=0;
            for(int i=0;i<4;i++) {
                double[] v=new double[3];
                for(int k=0;k<3;k++) {
                    var hit=b.get(3*i+k);
                    check(hit.event()==RayBatch.Event.SKY && hit.radiance()>0,"lower hemisphere");
                    v[k]=hit.radiance();
                }
                worst=Math.max(worst,Math.abs(ratio(v)-.337));
            }
            double light=b.get(0).radiance();
            System.out.printf(Locale.ROOT,"grey %.2f horizon %b down %.7f line error %.6f%n",grey,horizon,light,worst);
            check(worst<.01,"terrain lost solar line");
            return light;
        }
    }
    // For fixed extinction and direction the first-order response to
    // radius r is A+B*p(r). Recover the angular signature from three
    // measurements. This cancels the unknown cloud thickness, higher
    // orders, atmospheric transmission and incident spectrum.
    static final float[] BANDS={450,550,665};
    static final double[][] CORONA={
        {.5,.675,.580,.523}, {1.5,.771,.611,.347}, {2,.830,.819,.717}, {3,.687,.754,.827}
    };
    // Mie integrals at 6, 10 and 14 micrometres convolved once
    // with a uniform 3.2 degree spherical cap. We compare ratios of
    // differences so the incident spectrum and sky fill cancel.
    static final double[][] LUNAR={
        {.5,.7427,.7234,.6899},{1.5,.6075,.6194,.6313},{2,.4475,.3131,-.1434},
        {2.5,.7079,.6363,.5535},{3,.7819,.7723,.7234},{4,.6943,.7294,.7797}
    };
    static final double[][] BACK={
        {135,.636,.581,.545}, {139,.524,.506,.503}, {142,.700,.787,.782},
        {145,.595,.551,.469}, {176,.727,.756,.771}, {178,.658,.411,-.141}
    };

    static double[] sample(boolean below,boolean moon,float value,double[][] tests,boolean ice,float diameter) {
        int height=below?80:300,wall=below?300:80;
        // The broad lunar source gives a weak 46 degree arc in an
        // opaque slab. Resolve it in a thinner cloud, keeping the
        // original angular tests and signal threshold unchanged.
        var s=capture(height,wall,"",ice && diameter>0?".5":"1");
        // The right half of the view ends on a black plate. The left
        // half samples the dome. Both rays have the same polar angle.
        ByteBuffer q=bytes(100);
        for(int i=0;i<4;i++) q.putFloat(i<2?8:320).putFloat(wall&15).putFloat(i==0||i==3?7:9)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        s.sections.clear();
        s.sections.add(new SceneSnapshot.Section(0,wall>>4,0,1,q.putInt(0).flip()));
        var env=Environment.from(s.camera);
        if(ice) env.cloudIce(value); else env.cloudRadius(value);
        if(diameter>0) env.moonDiameter(diameter);
        if(moon) env.sun(0,-1,0,0,1).moonPhase(0);
        else env.sun(0,1,0,1,0);
        s.camera=env.snapshot();
        int count=tests.length*BANDS.length*2;
        double[] light=new double[count];
        try(var scene=RayScene.open(s)) {
            var batch=new RayBatch(count);
            for(var row:tests) {
                double theta=Math.toRadians(row[0]);
                for(float nm:BANDS) for(int sign:new int[]{1,-1}) {
                    var d=new Vec3(sign*(float)Math.sin(theta),(float)Math.cos(theta),0);
                    scene.primary(batch,d,nm,275,0);
                }
            }
            scene.trace(batch);
            for(int i=0;i<count;i+=2) {
                var plate=batch.get(i);
                var sky=batch.get(i+1);
                check(plate.event()==RayBatch.Event.SURFACE && sky.event()==RayBatch.Event.SKY,"half plate");
                light[i]=plate.aerialRadiance();
                light[i+1]=sky.radiance();
            }
        }
        return light;
    }

    static void angular(boolean below,boolean moon,float diameter) {
        double[][] tests=diameter>0?LUNAR:below?CORONA:BACK;
        var fine=sample(below,moon,6,tests,false,diameter);
        var coarse=sample(below,moon,14,tests,false,diameter);
        var middle=sample(below,moon,10,tests,false,diameter);
        int[] valid={0,0};
        double worst=0;
        for(int i=0;i<fine.length;i++) {
            int ray=i&1,k=i/2%BANDS.length;
            double[] row=tests[i/(2*BANDS.length)];
            double span=coarse[i]-fine[i];
            check(Double.isFinite(span+middle[i]),"invalid cloud radiance");
            if(Math.abs(span)<=.0001*Math.abs(middle[i])) continue;
            double value=(middle[i]-fine[i])/span;
            double error=Math.abs(value-row[k+1]);
            if(error>.025)
                System.out.printf(Locale.ROOT,"angle %.1f nm %.1f ray %d predicted %.4f measured %.4f%n",
                        row[0],BANDS[k],ray,row[k+1],value);
            worst=Math.max(worst,error);
            valid[ray]++;
        }
        System.out.printf(Locale.ROOT,"%s %s measurable plate %d dome %d angular error %.6f%n",
                moon?"moon":"sun",below?"corona":"cloudbow/glory",valid[0],valid[1],worst);
        check(Math.min(valid[0],valid[1])>=tests.length*2,"too little directional light");
        check(worst<.025,"radius signature");
    }

    // Inside each minimum deviation, smooth ice is darker than rough
    // ice. Near the inner edge the sign depends on the wavelength.
    static void halos(boolean moon,float diameter) {
        double[][] edge=diameter>0?new double[][] {
            {20,-1,-1,-1},{21.5,-1,1,1},{22.5,1,1,1},
            {44.2,-1,-1,-1},{45.5,-1,-1,1},{46.15,-1,1,1},{46.9,1,1,1}
        }:new double[][] {
            {20,-1,-1,-1},{21.9,-1,1,1},{22.45,1,1,1},
            {44.8,-1,-1,-1},{45.65,-1,-1,1},{46.15,-1,1,1},{46.9,1,1,1}
        };
        var rough=sample(true,moon,0,edge,true,diameter);
        var smooth=sample(true,moon,1,edge,true,diameter);
        var quarter=sample(true,moon,.25f,edge,true,diameter);
        int measured=0;
        double worst=0;
        for(int i=0;i<rough.length;i++) {
            int k=i/2%BANDS.length;
            double[] row=edge[i/(2*BANDS.length)];
            double span=smooth[i]-rough[i];
            check(Double.isFinite(span+quarter[i]),"nonfinite ice radiance");
            if(Math.abs(span)<=.00005*Math.abs(quarter[i])) continue;
            double ratio=(quarter[i]-rough[i])/span;
            if(span*row[1+k]<=0 || Math.abs(ratio-.25)>.012)
                throw new AssertionError("ice edge "+row[0]+" nm "+BANDS[k]+" ray "+(i%2)+
                        " span "+span+" quarter "+ratio);
            worst=Math.max(worst,Math.abs(ratio-.25));
            measured++;
        }
        System.out.printf(Locale.ROOT,"%s ice %d/%d signatures, mixture error %.7g%n",
                moon?"moon":"sun",measured,rough.length,worst);
        check(measured==rough.length,"unresolved ice edge");
    }

    public static void main(String[] args) {
        try {
            halos(false,0);
            halos(true,0);
            angular(true,false,0);
            angular(false,false,0);
            angular(true,true,0);
            halos(true,3.2f);
            angular(true,true,3.2f);
            probe(80,300,"");
            probe(190,300,"");
            probe(300,80,"");
            probe(80,300,"sky=.5");
            double dark=ground(.04f,false),mid=ground(.32f,false),light=ground(.60f,false);
            check(light>dark && Math.abs((light+dark)*.5/mid-1)<.001,"ground reflectance linearity");
            ground(.21f,true);
            System.out.println("PASS spectral cloud daylight");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
