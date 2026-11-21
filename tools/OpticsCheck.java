import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Headless tests of the production PTX and triangle traversal. One block is one metre. */
public final class OpticsCheck {
    static final int W=240, H=160;
    static final ByteBuffer linear=buffer(W*H*16);
    static ByteBuffer buffer(int bytes) { return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q,float x,float y,float z) {
        q.putFloat(x).putFloat(y).putFloat(z).putFloat(.5f).putFloat(.5f).putInt(-1);
    }
    // Horizontal or sloped XZ sheet. The two heights apply at the two X endpoints.
    static void sheet(ByteBuffer q,float x0,float x1,float y0,float y1,float z0,float z1,int m,boolean up) {
        vertex(q,x0,y0,z0);
        if(up) { vertex(q,x0,y0,z1); vertex(q,x1,y1,z1); vertex(q,x1,y1,z0); }
        else { vertex(q,x1,y1,z0); vertex(q,x1,y1,z1); vertex(q,x0,y0,z1); }
        q.putInt(m);
    }
    static void scene(boolean water,boolean prism) {
        NativeBridge.reset();
        ByteBuffer q=buffer(6*100);
        sheet(q,-62,62,0,0,-62,62,0,true);
        if(water) sheet(q,-30,30,4,4,-30,30,3,true);
        if(prism) {
            // Collimate sunlight through a 0.8 m slit. Both vertical side faces
            // of the distant prism lie outside every tested beam.
            sheet(q,-55,-.4f,32,32,-55,55,0,true);
            sheet(q,.4f,55,32,32,-55,55,0,true);
            sheet(q,-4,4,30,30,-22,22,1,true);
            sheet(q,-4,4,21.6f,26.4f,-22,22,1,false);
        }
        int count=q.position()/100;
        q.flip(); NativeBridge.section(0,0,0,q,count);
    }
    static float[] camera(float x,float height,float fov,boolean underwater,float phase) {
        float[] c=new float[24];
        c[0]=x;c[1]=height;c[4]=-1;c[6]=1;c[11]=-1;
        c[12]=fov;c[13]=(float)W/H;c[15]=1;c[17]=1;
        c[18]=phase;c[19]=underwater?1:0;c[23]=100;
        return c;
    }
    static float[] render(float[] c,int flags) {
        for(int i=0;i<40;++i) NativeBridge.render(0,W,H,c,flags,5,480);
        NativeBridge.readLinear(linear);
        float[] out=new float[W*H*4]; linear.asFloatBuffer().get(out);
        return out;
    }
    static double[] ratio(float[] a,float[] b,int channel) {
        double sum=0,square=0; int count=0;
        for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) {
            int i=4*(y*W+x)+channel;
            double r=a[i]/b[i];
            if(!Double.isFinite(r)) throw new AssertionError("Receiver has non-finite flux");
            sum+=r;square+=r*r;++count;
        }
        double mean=sum/count;
        return new double[]{mean,Math.sqrt(Math.max(0,square/count-mean*mean))};
    }
    static double centroid(float[] img,float[] c,int channel) {
        double flux=0,moment=0;
        for(int y=H/3;y<2*H/3;y++) for(int x=1;x<W-1;x++) {
            double pos=c[0]+c[1]*c[12]*c[13]*(2.0*(x+.5)/W-1.0);
            if(pos < -15 || pos > -2) continue;
            double e=img[4*(y*W+x)+channel]; flux+=e; moment+=pos*e;
        }
        if(!(flux>1)) throw new AssertionError("Prism did not illuminate the receiver");
        return moment/flux;
    }
    static double predictedOffset(double index) {
        double cos=1/Math.sqrt(1+.6*.6), sin=.6*cos;
        double a=index*cos-Math.sqrt(1-index*index*sin*sin);
        return 24*(-sin*a)/(index-a*cos);
    }
    static void tintLast(ByteBuffer q,int rgba) {
        int start=q.position()-100;
        for(int i=0;i<4;i++) q.putInt(start+24*i+20,rgba);
    }
    static double greenFraction(double degrees) {
        float[] c=camera(0,1.5f,.001f,true,-1);
        double angle=Math.toRadians(degrees);
        c[3]=(float)Math.sin(angle); c[4]=(float)Math.cos(angle);
        c[6]=0; c[8]=1; c[9]=-c[4]; c[10]=c[3]; c[11]=0; c[17]=0;
        float[] image=render(c,0);
        int at=4*(H/2*W+W/2);
        return image[at+1]/(image[at]+image[at+1]);
    }
    static void check(boolean valid,String label) { if(!valid) throw new AssertionError(label); }
    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        NativeBridge.load();
        try {
            ByteBuffer white=buffer(4); white.putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(1,1,white);
            float[] c=camera(0,3.5f,1.75f,true,-1);
            scene(true,false);
            float[] straight=render(c,0), flat=render(c,2);
            // A phase >= 0 enables the production water wave normals.
            c[18]=12;
            float[] ripple=render(c,6);
            double[] f=ratio(flat,straight,1), w=ratio(ripple,flat,1);
            double n=1.3335, transmission=1-Math.pow((n-1)/(n+1),2);
            double reflectance=Math.pow(((187/255.0)+.055)/1.055,2.4);
            double predicted=4.12/Math.PI*reflectance*transmission*Math.exp(-.04*(4+3.5));
            double center=flat[4*(H/2*W+W/2)+1];
            System.out.printf("Flat-water linear green radiance: GPU %.6f, independent Fresnel/Beer/Lambert %.6f%n",center,predicted);
            System.out.printf("Flat water: photon / analytical straight transmission, mean %.6f, spatial SD %.6f%n",f[0],f[1]);
            System.out.printf("Rippled / flat receiver irradiance, mean %.6f, spatial SD %.6f%n",w[0],w[1]);
            check(Math.abs(f[0]-1)<.035 && f[1]<.06,"Flat-water photon normalization");
            check(Math.abs(center/predicted-1)<.035,"Absolute radiometric scale");
            check(Math.abs(w[0]-1)<.12 && w[1]>f[1]+.04,"Caustics must redistribute local energy");
            scene(false,true);
            float[] p=camera(-8.0f,7,.86f,false,-1);
            float[] achromatic=render(p,2), dispersed=render(p,6);
            double off=centroid(achromatic,p,2)-centroid(achromatic,p,0);
            double actual=centroid(dispersed,p,2)-centroid(dispersed,p,0);
            double expected=predictedOffset(1.52238)-predictedOffset(1.51432);
            System.out.printf("Prism blue minus red centroid (m): dispersion off %.6f, on %.6f, Snell %.6f%n",off,actual,expected);
            check(Math.abs(off)<.025 && Math.abs(actual-expected)<.045 && actual<-.08,"Prism spectral split");
            NativeBridge.reset();
            ByteBuffer q=buffer(300);
            sheet(q,-40,40,-3,-3,-40,40,5,true); tintLast(q,0xff0000ff);
            sheet(q,-40,40,2,2,-40,40,3,true);
            sheet(q,-40,40,6,6,-40,40,5,false); tintLast(q,0xff00ff00);
            q.flip(); NativeBridge.section(0,0,0,q,3);
            double below=greenFraction(47),above=greenFraction(50);
            System.out.printf("Water/air critical angle %.4f deg: green share at 47 deg %.6f, at 50 deg %.6f%n",
                              Math.toDegrees(Math.asin(1/n)),below,above);
            check(below>.2 && above<.005,"Total internal reflection must block above-water green light");
            System.out.println("PASS: production OptiX path, photon energy, water caustics, prism dispersion, total internal reflection.");
        } finally { NativeBridge.close(); }
    }
}
