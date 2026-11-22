import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Headless tests of the production PTX and triangle traversal. One block is one metre. */
public final class OpticsCheck {
    static final int W=240, H=160;
    static final ByteBuffer linear=buffer(W*H*16);
    static ByteBuffer buffer(int bytes) { return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()); }
    // Atlas texel 0 is fully transparent (glass body), texel 1 is opaque grey.
    static float u=.75f;
    static void vertex(ByteBuffer q,float x,float y,float z) {
        q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1);
    }
    // Horizontal or sloped XZ sheet. The two heights apply at the two X endpoints.
    static void sheet(ByteBuffer q,float x0,float x1,float y0,float y1,float z0,float z1,int m,boolean up) {
        u=m==1?.25f:.75f;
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
        for(int i=0;i<40;++i) NativeBridge.render(0,W,H,c,flags|16,5,480);
        NativeBridge.readLinear(linear);
        float[] out=new float[W*H*4]; linear.asFloatBuffer().get(out);
        return out;
    }
    // Progressive reference accumulation (flag 32) of a static camera.
    static float[] reference(float[] c,int flags) { return reference(c,flags,5,1500); }
    static float[] reference(float[] c,int flags,int bounces,int frames) { return frames(c,flags|32,bounces,frames); }
    // Real-time temporal accumulation (history capped at 64 frames while static).
    static float[] frames(float[] c,int flags,int bounces,int frames) {
        for(int i=0;i<frames;++i) NativeBridge.render(0,W,H,c,flags,bounces,0);
        NativeBridge.readLinear(linear);
        float[] out=new float[W*H*4]; linear.asFloatBuffer().get(out);
        return out;
    }
    // Mean of independent 64-frame real-time snapshots (the history is capped at 64 frames).
    static float[] snapshots(float[] c,int flags,int bounces,int count) {
        float[] mean=new float[W*H*4];
        for(int s=0;s<count;++s) {
            float[] one=frames(c,flags,bounces,64);
            for(int i=0;i<mean.length;i++) mean[i]+=one[i]/count;
        }
        return mean;
    }
    static float[] wide(float[] c) { return java.util.Arrays.copyOf(c,32); }
    static void flat(ByteBuffer q,float x0,float x1,float z0,float z1,float y,float texel,int m) {
        u=texel; vertex(q,x0,y,z0); vertex(q,x0,y,z1); vertex(q,x1,y,z1); vertex(q,x1,y,z0); q.putInt(m);
    }
    // Contrast between the brightest and darkest tenth of the central pixels (green).
    static double contrast(float[] img) {
        int n=0; double[] v=new double[W*H];
        for(int y=H/4;y<H-H/4;y++) for(int x=W/4;x<W-W/4;x++) v[n++]=img[4*(y*W+x)+1];
        double[] s=java.util.Arrays.copyOf(v,n); java.util.Arrays.sort(s);
        double lo=0,hi=0; int k=n/10;
        for(int i=0;i<k;i++) { lo+=s[i]; hi+=s[n-1-i]; }
        return (hi-lo)/(hi+lo);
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
    // Ratio of ROI totals: unlike per-pixel ratios it stays meaningful for noisy estimators.
    static double total(float[] a,float[] b,int channel) {
        double sa=0,sb=0;
        for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) { int i=4*(y*W+x)+channel; sa+=a[i]; sb+=b[i]; }
        return sa/sb;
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
            ByteBuffer white=buffer(8); white.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,white);
            float[] c=camera(0,3.5f,1.75f,true,-1);
            scene(true,false);
            float[] straight=render(c,0), flat=render(c,2);
            // A phase >= 0 enables the production water wave normals.
            c[18]=12;
            float[] ripple=render(c,6);
            double[] f=ratio(flat,straight,1), w=ratio(ripple,flat,1);
            double n=1.3335, transmission=1-Math.pow((n-1)/(n+1),2);
            double reflectance=Math.pow(((187/255.0)+.055)/1.055,2.4);
            // Default material: LabPBR smoothness 40/255, F0 10/255. Camera and sun both on the
            // normal: Ashikhmin-Shirley diffuse 28/(23 pi) Rd (1-F0) (1-.5^5)^2 plus GGX with
            // D=1/(pi a^2), V=1/4, F=F0.
            double f0=10/255.0, a=Math.pow(1-40/255.0,2), coupling=1-Math.pow(.5,5);
            double brdf=28/(23*Math.PI)*reflectance*(1-f0)*coupling*coupling+f0/(4*Math.PI*a*a);
            double predicted=4.2*brdf*transmission*Math.exp(-(.085+.014)*(4+3.5));
            double center=flat[4*(H/2*W+W/2)+1];
            System.out.printf("Flat-water linear green radiance: GPU %.6f, independent Fresnel/Beer/GGX+AS %.6f%n",center,predicted);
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
            // MIS consistency: a glossy floor under an area light and the sky. Light sampling
            // (emitter grid + environment, MIS) and pure GGX/Lambert BSDF sampling are both
            // unbiased, so their converged means must agree.
            NativeBridge.reset();
            ByteBuffer spec=buffer(8), normals=buffer(8);
            spec.putInt(0xff000a28).putInt(0xff0010d0).flip();
            normals.putInt(0xffff8080).putInt(0xffff8080).flip();
            NativeBridge.pbrAtlas(2,1,spec,normals);
            q=buffer(200);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-1.5f,1.5f,3,3,-1.5f,1.5f,5|(16<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,2);
            float[] m=camera(.6f,1.6f,.5f,false,-1);
            m[15]=.6f; m[14]=.8f;
            float[] withNee=reference(m,1), bsdfOnly=reference(m,1|64);
            double mis=total(withNee,bsdfOnly,1);
            System.out.printf("Glossy floor, light+BSDF MIS / BSDF-only %.4f%n",mis);
            check(Math.abs(mis-1)<.02,"MIS must not change the converged mean");
            // Last bounce: with no BSDF continuation the light samples are the only strategy
            // and must take full weight. Direct light only (GI off) against BSDF sampling that
            // stops at the second vertex (the lamp or the sky). Night: no sun.
            float[] night=camera(.6f,1.6f,.5f,false,-1);
            night[17]=0;
            // Real-time estimator: reference mode deliberately ignores the bounce cap.
            float[] direct=frames(night,0,5,1500), bsdfDirect=frames(night,1|64,2,1500);
            double last=total(direct,bsdfDirect,1);
            System.out.printf("Glossy floor, direct light only: light sampling / BSDF sampling %.4f%n",last);
            check(Math.abs(last-1)<.02,"Light samples at the last vertex need full weight");
            // A parallel glass slab between a floor and a lamp: straight shadow rays (Fresnel on
            // the refracted direction) against refracted BSDF paths, real-time estimator.
            NativeBridge.reset();
            q=buffer(400);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-40,40,2,2,-40,40,1,true);
            sheet(q,-40,40,1.5f,1.5f,-40,40,1,false);
            sheet(q,-1.5f,1.5f,4,4,-1.5f,1.5f,5|(24<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,4);
            float[] slab=camera(.6f,1.2f,.6f,false,-1);
            slab[17]=0;
            double glass=total(snapshots(slab,1,5,24),snapshots(slab,1|64,5,24),1);
            System.out.printf("Floor under a glass slab: NEE+MIS / BSDF-only %.4f%n",glass);
            check(Math.abs(glass-1)<.03,"Light through a parallel slab must agree between strategies");
            // Under water, a lamp above the surface: straight connections out of water are not
            // light paths, so both estimators must converge to the refracted (BSDF) result.
            // Reference accumulation: the plain mean of many frames.
            NativeBridge.reset();
            q=buffer(300);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-40,40,4,4,-40,40,3,true);
            sheet(q,-1.5f,1.5f,7,7,-1.5f,1.5f,5|(24<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,3);
            float[] diver=camera(.6f,2.5f,.6f,true,-1);
            diver[17]=0;
            double water=total(reference(diver,1,5,1500),reference(diver,1|64,5,1500),1);
            System.out.printf("Floor under water, lamp above: NEE+MIS / BSDF-only %.4f%n",water);
            check(Math.abs(water-1)<.02,"Light from above water must agree between strategies");
            // Air haze: unscattered light from a lamp 25 blocks up is attenuated along the
            // whole connection, contact gap included. Green extinction .04 per block. The lamp's
            // share is isolated as (lamp on) - (lamp off); the night sky is attenuated differently.
            float[] clear=wide(camera(0,.5f,.3f,false,-1)), hazy=wide(camera(0,.5f,.3f,false,-1));
            clear[17]=0; hazy[17]=0; hazy[31]=.05f;
            double[] lampOnly=new double[2];
            for(int lamp=1;lamp>=0;--lamp) {
                NativeBridge.reset();
                q=buffer(200);
                sheet(q,-40,40,0,0,-40,40,0,true);
                if(lamp==1) sheet(q,-1,1,25,25,-1,1,5|(255<<8),false);
                q.flip(); NativeBridge.section(0,0,0,q,1+lamp);
                float[] h=reference(hazy,0,5,1200), k=reference(clear,0,5,1200);
                double sh=0,sk=0;
                for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) { sh+=h[4*(y*W+x)+1]; sk+=k[4*(y*W+x)+1]; }
                lampOnly[0]+=(lamp==1?1:-1)*sh; lampOnly[1]+=(lamp==1?1:-1)*sk;
            }
            double fog=lampOnly[0]/lampOnly[1];
            double fogExpected=Math.exp(-.04*25.5);
            System.out.printf("Lamp through haze: lamp-lit floor with / without haze %.4f, exp(-sigma d) %.4f%n",fog,fogExpected);
            check(Math.abs(fog/fogExpected-1)<.04,"Haze must attenuate light connections");
            // Motion: two-pixel black/white stripes, camera translating half a pixel per frame.
            // Texture detail must not be smeared by repeated history resampling.
            NativeBridge.reset();
            ByteBuffer stripes=buffer(8); stripes.putInt(0xff0a0a0a).putInt(0xfff0f0f0).flip();
            NativeBridge.atlas(2,1,stripes);
            ByteBuffer rough=buffer(8); rough.putInt(0xff000a28).putInt(0xff000a28).flip();
            ByteBuffer up=buffer(8); up.putInt(0xffff8080).putInt(0xffff8080).flip();
            NativeBridge.pbrAtlas(2,1,rough,up);
            q=buffer(100*161);
            for(int i=0;i<160;i++) flat(q,-4+.05f*i,-4+.05f*(i+1),-3,3,0,(i&1)==0?.25f:.75f,0);
            flat(q,-40,40,-40,40,-.01f,.75f,0);
            q.flip(); NativeBridge.section(0,0,0,q,161);
            float[] pan=camera(0,4,.5f,false,-1);
            double still=contrast(frames(pan,16,5,48));
            for(int i=0;i<48;i++) { pan[0]+=.0125f; NativeBridge.render(0,W,H,pan,16,5,0); }
            NativeBridge.readLinear(linear);
            float[] moved=new float[W*H*4]; linear.asFloatBuffer().get(moved);
            double moving=contrast(moved);
            System.out.printf("Stripes, half-pixel motion per frame: contrast still %.4f, moving %.4f%n",still,moving);
            check(moving>.85*still,"Moving textures must stay sharp");
            System.out.println("PASS: production OptiX path, photon energy, water caustics, prism dispersion, total internal reflection, MIS, last-bounce weights, slab and water connections, haze, motion sharpness.");
        } finally { NativeBridge.close(); }
    }
}
