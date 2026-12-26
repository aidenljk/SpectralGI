import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** End-to-end finite-disc energy behind smooth glass, including internal reflections. */
public final class WindowSunTest {
    static final int W=48,H=32,N=W*H, SAMPLES=Integer.getInteger("samples",256);
    static final int TRIALS=Integer.getInteger("trials",4);
    static final int TINT=0xaaaaaa02, STOP=5|(1<<18);
    static final double X=.6, Y=.8, IOR=1.51852;
    static final int LIVE=-1, CPU=-2;
    static final ByteBuffer film=memory(N*16);
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static void face(ByteBuffer b,float x0,float y0,float x1,float y1,float span,int m) {
        for(int i=0;i<4;i++) b.putFloat(i<2?x0:x1).putFloat(i<2?y0:y1).putFloat(i==0||i==3?-span:span)
            .putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(m);
    }
    static double fresnel(double c) { return fresnel(c,IOR); }
    static double fresnel(double c,double n) {
        double t=Math.sqrt(1-(1-c*c)/(n*n));
        double s=(c-n*t)/(c+n*t), p=(n*c-t)/(n*c+t);
        return (s*s+p*p)/2;
    }
    static double transmittance() {
        // Neutral filter with a known one-metre transmission. Account for
        // oblique Beer attenuation and every pair of internal reflections.
        double t=Math.pow(.15+.845*170/255.,1/Math.sqrt(1-X*X/(IOR*IOR)));
        double r=fresnel(Y);
        return (1-r)*(1-r)*t/(1-r*r*t*t);
    }

    enum Geometry { BARE, SLAB, MIRROR, OCCLUDED }
    static void fixture(Geometry shape) {
        var q=memory(400);
        // The camera sees only a small receiver. Light reflected back
        // down by the lower interface misses this patch by several metres.
        face(q,-.12f,0,.12f,0,.12f,0);
        if(shape==Geometry.SLAB) {
            face(q,32,3,-32,3,32,TINT);
            face(q,-32,4,32,4,32,TINT);
        }
        if(shape==Geometry.MIRROR || shape==Geometry.OCCLUDED) {
            // Block the direct disc but leave the image source visible.
            face(q,.25f,2,24,2,24,STOP);
            face(q,-3,9,-3,2,24,1);
            if(shape==Geometry.OCCLUDED) face(q,-12,2,-.25f,2,24,STOP);
        }
        int n=q.position()/100;
        NativeBridge.offlineSection(0,0,0,q.flip(),n);
        NativeBridge.section(0,0,0,q.rewind(),n);
    }
    static double[] estimate(int mode,int trial,double elevation) throws Exception {
        float[] c=new float[32];
        c[1]=1;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.035f;c[13]=(float)W/H;
        c[14]=(float)Math.sqrt(1-elevation*elevation);c[15]=(float)elevation;c[17]=1;c[18]=-1;c[23]=96;c[27]=1;
        String lights="spectralgi 1\nsky=0\nkey=1\n";
        if(elevation!=Y) {
            c[12]=.009f;
            // Match the receiver interface to glass. Reflection vanishes
            // and the immersed receiver is Lambertian at both elevations.
            lights+="index=vec3(1.33,1.5,1.31)\nf0=.04\nalbedo=.5\n";
        }
        c=GraphicsProgram.compile(lights).apply(c);
        int count=SAMPLES;
        if(mode==LIVE) {
            int flags=1|4|32|NativeBridge.SPECTRAL_WALK;
            for(int i=0;i<count;i++) NativeBridge.render(0,W,H,c,flags,8,0);
            NativeBridge.readLinear(film);
        } else {
            float[] settings={0,3,1,1,0,8,0,0,0,1,0,64,8,0,0,.5f,0,1201+trial*1039,Math.max(0,mode),.05f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(mode==CPU) {
                NativeBridge.offlineCpuSchedule(0,count);
                NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+45_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<count && System.nanoTime()<end) Thread.sleep(10);
                } finally { NativeBridge.offlineCpuStop(); }
                for(int i=0;i<film.capacity();i+=8) film.putLong(i,0L);
                NativeBridge.offlineCpuRead(film,null,null,null);
            } else {
                int step=mode<2?16:1;
                for(int i=0;i<count;i+=step) NativeBridge.offlineRender(Math.min(count-i,step),0,0,W,H);
                NativeBridge.offlineRead(film,null,null,null,null);
            }
        }
        var f=film.asFloatBuffer();
        double sum=0,peak=0;
        for(int i=0;i<N;i++) {
            float n=f.get(4*i+3);
            if(n<=0 || mode<=1 && n!=count) throw new AssertionError("film "+n+" expected "+count);
            double y=(.2126*f.get(4*i)+.7152*f.get(4*i+1)+.0722*f.get(4*i+2))/(mode==LIVE?1:n);
            sum+=y; peak=Math.max(y,peak);
        }
        if(!Double.isFinite(sum)) throw new AssertionError("nonfinite");
        return new double[]{sum/N,peak};
    }

    // For a collimated source the angular Jacobian cancels the n^2
    // radiance factor. Only the exterior cosine, interface transmission
    // and the angle-dependent Beer attenuation survive in the ratio.
    static double contactFlux(double elevation) {
        double ct=Math.sqrt(1-(1-elevation*elevation)/2.25);
        return elevation*(1-fresnel(elevation,1.5))*Math.pow(.15+.845*170/255.,.8/ct);
    }
    static void contact(int mode,int runs) throws Exception {
        var q=memory(200);
        face(q,-.025f,0,.025f,0,.025f,0);
        face(q,-16,.8f,16,.8f,16,TINT);
        NativeBridge.offlineSection(0,0,0,q.flip(),2);
        NativeBridge.section(0,0,0,q.rewind(),2);
        double[] cosines={.92,.31},mean={0,0},peak={0,0};
        for(int a=0;a<2;a++) {
            for(int i=0;i<runs;i++) {
                var r=estimate(mode,i,cosines[a]);
                mean[a]+=r[0]/runs;
                peak[a]=Math.max(peak[a],r[1]);
            }
        }
        double rel=mean[1]/mean[0], expected=contactFlux(cosines[1])/contactFlux(cosines[0]);
        System.out.printf(Locale.ROOT,"mode %d contact %.6f %.6f relative %.6f (%.6f) max/mean %.3f %.3f%n",
                mode,mean[0],mean[1],rel,expected,peak[0]/mean[0],peak[1]/mean[1]);
        if(!(mean[0]>.002 && Math.abs(rel/expected-1)<.03))
            throw new AssertionError("dielectric exit irradiance");
        if(mode<=1 && (peak[0]>5*mean[0] || peak[1]>9*mean[1])) throw new AssertionError("unresolved dielectric exit");
    }

    static void test(int mode) throws Exception {
        int runs=mode<0?1:TRIALS;
        double[] mean=new double[4],peak=new double[4];
        for(var shape:Geometry.values()) {
            fixture(shape);
            int a=shape.ordinal();
            for(int i=0;i<runs;i++) {
                var r=estimate(mode,i,Y);
                mean[a]+=r[0]/runs;
                peak[a]=Math.max(peak[a],r[1]);
            }
        }
        double plate=mean[1]/mean[0],mirror=mean[2]/mean[0];
        System.out.printf(Locale.ROOT,
                "mode %d bare %.6f trans %.6f (%.6f) mirror %.6f (%.6f) occluded %.8g max/mean %.3f %.3f%n",
                mode,mean[0],plate,transmittance(),mirror,fresnel(X),mean[3],peak[1]/mean[1],peak[2]/mean[2]);
        if(!(mean[0]>.005) || mean[3]>1.e-6 || Math.abs(plate-transmittance())>.012 || Math.abs(mirror-fresnel(X))>.006)
            throw new AssertionError("incorrect glass solar transfer");
        if(mode<=1 && (peak[1]>3*mean[1] || peak[2]>9*mean[2])) throw new AssertionError("unresolved solar disc");
        contact(mode,runs);
    }
    public static void main(String[] args) throws Exception {
        if(SAMPLES<64 || TRIALS<1) throw new IllegalArgumentException();
        NativeBridge.load();
        try {
            NativeBridge.reset(); NativeBridge.offlineReset();
            var grey=memory(4).putInt(0,0xffbcbcbc);
            NativeBridge.atlas(1,1,grey); NativeBridge.offlineAtlas(1,1,grey);
            if(System.getProperty("mode")!=null) test(Integer.getInteger("mode"));
            else for(int mode:new int[]{0,CPU,LIVE}) test(mode);
            System.out.println("PASS glass solar energy and visibility");
        } finally {NativeBridge.offlineClose();NativeBridge.close();}
    }
}
