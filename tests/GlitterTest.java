import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A flat mirror sees the whole disc through a narrow capillary lobe.
 * Measure linear power, concentration and the sign of the crescent before
 * reconstruction. A point light can have the right flux and a wrong peak. */
public final class GlitterTest {
    private static final int SIZE=161,N=SIZE*SIZE;
    private static final float FOV=.044f;
    private static final int FRAMES=Integer.getInteger("frames",6);
    private static final boolean REPORT=Boolean.getBoolean("reportOnly");
    private static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    private static void sheet(ByteBuffer q,float y,int material,int rgba) {
        for(int i=0;i<4;++i)
            q.putFloat(i<2?-64:64).putFloat(y).putFloat(i==0||i==3?-64:64)
                    .putFloat(.5f).putFloat(.5f).putInt(rgba);
        q.putInt(material);
    }
    private record Spot(double flux,double centroid,double peak,double concentration) {}
    private static Spot measure(float nv,int phase,float diameter) {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
        ByteBuffer q=bytes(200);
        sheet(q,0,3,-1);
        sheet(q,-.05f,0,0xff000000);
        NativeBridge.section(0,0,0,q.flip(),2);
        boolean sun=phase==-2;
        float a=(float)Math.sqrt(1.-nv*nv);
        float[] camera=new float[32];
        camera[1]=1; camera[2]=-a/nv;
        camera[4]=-nv; camera[5]=a; camera[6]=-1; camera[10]=a; camera[11]=nv;
        camera[12]=FOV; camera[13]=1; camera[18]=-1; camera[23]=128; camera[27]=camera[29]=1;
        Environment env=Environment.from(camera).sun(0,sun?nv:-nv,sun?a:-a,sun?1:0,sun?0:1)
                .sky(true,2.2f).night(0,0).aerialPerspective(false);
        if(!sun) env.moonPhase(phase).moonDiameter(diameter);
        float[] c=env.snapshot();
        var pixels=bytes(16*N);
        var f=pixels.asFloatBuffer();
        double[] y=new double[N];
        for(int t=-3;t<FRAMES;++t) {
            NativeBridge.render(0,SIZE,SIZE,c,5,3,0);
            if(t<0) continue;
            NativeBridge.readLinear(pixels);
            for(int i=0;i<N;++i)
                y[i]+=(.2126*f.get(i*4)+.7152*f.get(i*4+1)+.0722*f.get(i*4+2))/FRAMES;
        }
        double step=2.*FOV/SIZE,radius=Math.toRadians(.5*diameter);
        double flux=0.,cx=0.,top=0.;
        for(int i=0;i<N;++i) {
            double x=(i%SIZE-SIZE/2)*step,v=(i/SIZE-SIZE/2)*step;
            if(!(y[i]>=0. && Double.isFinite(y[i]))) throw new AssertionError("invalid radiance");
            double value=y[i]*step*step/Math.pow(1+x*x+v*v,1.5);
            flux+=value;
            cx+=x*value;
            top=Math.max(top,y[i]);
        }
        double ratio=Math.PI*radius*radius*top/flux;
        var spot=new Spot(flux,cx/(flux*radius),top,ratio);
        System.out.printf(Locale.ROOT,"GLINT cos %.4f phase %d diameter %.3f flux %.7g centroid %+.4f peak %.6g concentration %.4f%n",
                nv,phase,diameter,flux,spot.centroid,top,ratio);
        if(!(flux>0 && Double.isFinite(ratio))) throw new AssertionError("missing reflection");
        return spot;
    }
    public static void main(String[] args) {
        if(!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE"))) throw new IllegalArgumentException("raw samples required");
        NativeBridge.load();
        try {
            for(float angle:new float[]{.998f,.68f,.28f,.08f}) {
                Spot s=measure(angle,-2,.5387f);
                if(!REPORT && !(s.concentration>.28 && s.concentration<1.05 && Math.abs(s.centroid)<.025))
                    throw new AssertionError("point-like solar reflection "+s);
            }
            Spot small=measure(.28f,-1,.52f),large=measure(.28f,-1,1.25f);
            Spot full=measure(.28f,0,1.25f);
            Spot left=measure(.28f,3,1.25f),right=measure(.28f,5,1.25f);
            if(REPORT) return;
            if(!(large.peak/small.peak<.5 && Math.abs(large.flux/small.flux-1.)<.10))
                throw new AssertionError("lunar diameter must redistribute energy");
            if(!(Math.abs(full.centroid)<.12 && left.centroid<-.55 && right.centroid>.55 &&
                 Math.abs(left.flux/right.flux-1.)<.10))
                throw new AssertionError("lunar phase in reflection");
            System.out.println("PASS resolved solar disc and lunar phase on water");
        } finally { NativeBridge.close(); }
    }
}
