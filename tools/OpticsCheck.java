import dev.spectralgi.Contacts;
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
        u=(m&255)==1||(m&255)==2?.25f:.75f;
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
    // Independent solid-angle quadrature of the immersed dielectric. The
    // renderer uses visible-normal sampling in its preintegration instead.
    static double immersedSpec(double nv,double a,double eta) {
        final int rings=96, azimuths=192;
        double a2=a*a, sv=Math.sqrt(a2+(1-a2)*nv*nv), sum=0;
        for(int j=0;j<rings;j++) {
            double nl=(j+.5)/rings, sl=Math.sqrt(a2+(1-a2)*nl*nl);
            double visibility=.5/(nl*sv+nv*sl), side=Math.sqrt((1-nv*nv)*(1-nl*nl));
            for(int i=0;i<azimuths;i++) {
                double vl=nv*nl+side*Math.cos((i+.5)*Math.PI/azimuths);
                double vh=Math.sqrt((1+vl)/2), nh=(nl+nv)/(2*vh);
                double g=1+(a2-1)*nh*nh, d=a2/(Math.PI*g*g);
                double tq=eta*eta-1+vh*vh;
                double f=1;
                if(tq>0) {
                    double t=Math.sqrt(tq);
                    double rs=(vh-t)/(vh+t), rp=(eta*eta*vh-t)/(eta*eta*vh+t);
                    f=.5*(rs*rs+rp*rp);
                }
                sum+=d*visibility*f*nl;
            }
        }
        return sum*2*Math.PI/(rings*azimuths);
    }
    static double immersedNormal(double albedo,double rough,double airF0,double host) {
        double s=Math.sqrt(airF0), eta=(1+s)/((1-s)*host), a=rough*rough;
        double transmission=1-immersedSpec(1,a,eta), average=0;
        for(int i=0;i<96;i++) {
            double mu=(i+.5)/96;
            average+=2*mu*(1-immersedSpec(mu,a,eta))/96;
        }
        double r=(eta-1)/(eta+1);
        return albedo*transmission*transmission/(Math.PI*average)+r*r/(4*Math.PI*a*a);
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
    // Green (lamp above the water) and red (floor below) linear radiance along one underwater view.
    static double[] greenAndRed(double degrees) {
        float[] c=camera(0,1.5f,.001f,true,-1);
        double angle=Math.toRadians(degrees);
        c[3]=(float)Math.sin(angle); c[4]=(float)Math.cos(angle);
        c[6]=0; c[8]=1; c[9]=-c[4]; c[10]=c[3]; c[11]=0; c[17]=0;
        float[] image=render(c,0);
        int at=4*(H/2*W+W/2);
        return new double[]{image[at+1],image[at]};
    }
    static void check(boolean valid,String label) { if(!valid) throw new AssertionError(label); }
    public static void main(String[] args) throws java.io.IOException {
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
            // F0 is authored in air. The receiver sees water on both paths.
            double brdf=immersedNormal(reflectance,1-40/255.0,10/255.0,n);
            double predicted=12.6*brdf*transmission*Math.exp(-(.085+.014)*(4+3.5));
            double center=flat[4*(H/2*W+W/2)+1];
            System.out.printf("Flat-water linear green radiance: GPU %.6f, independent Fresnel/Beer/immersed GGX %.6f%n",center,predicted);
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
            // Beyond the critical angle the view reflects totally: the lamp above is no longer seen
            // directly. A little green remains legitimately: the floor's white specular lobe reflects
            // the lamp through the surface (the last vertex now samples every light).
            double[] below=greenAndRed(47),above=greenAndRed(50);
            double greenShare=below[0]/(below[0]+below[1]), blocked=above[0]/below[0];
            System.out.printf("Water/air critical angle %.4f deg: green share at 47 deg %.6f; green at 50 deg / 47 deg %.6f%n",
                              Math.toDegrees(Math.asin(1/n)),greenShare,blocked);
            check(greenShare>.2 && blocked<.1,"Total internal reflection must block above-water green light");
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
            // Last vertex: light samples (MIS) plus the terminal BSDF sample that only collects what it
            // hits. Direct light only (GI off) against BSDF sampling capped at one scattering vertex.
            float[] night=camera(.6f,1.6f,.5f,false,-1);
            night[17]=0;
            // Real-time estimator: reference mode deliberately ignores the bounce cap.
            float[] direct=frames(night,0,5,1500), bsdfDirect=frames(night,1|64,1,1500);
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
            // A shutter 1/64 block below the lamp must block all of its direct light (oracle 0):
            // shadow rays have to reach the lamp surface, not stop a fixed gap before it.
            float[] under=camera(.3f,.8f,.4f,false,-1);
            under[17]=0;
            // Configurations: lamp | lamp + shutter | shutter only | neither (sky baselines).
            double[] share=new double[4];
            for(int config=0;config<4;++config) {
                NativeBridge.reset();
                NativeBridge.atlas(2,1,white);
                q=buffer(300);
                sheet(q,-40,40,0,0,-40,40,0,true);
                if(config<2) sheet(q,-1.5f,1.5f,3,3,-1.5f,1.5f,5|(40<<8),false);
                if(config==1 || config==2) sheet(q,-3,3,3-1/64f,3-1/64f,-3,3,0,false);
                int quads=q.position()/100;
                q.flip(); NativeBridge.section(0,0,0,q,quads);
                float[] img=reference(under,0,5,600);
                for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) share[config]+=img[4*(y*W+x)+1];
            }
            double leak=(share[1]-share[2])/(share[0]-share[3]);
            System.out.printf("Lamp behind a shutter 1/64 block below it: direct share %.4f of the bare lamp (oracle 0)%n",leak);
            check(Math.abs(leak)<.01,"Occluders right in front of a lamp must block it");
            // Rotating a striped environment about the floor normal cannot change the floor's
            // irradiance; the baked table may steer samples but must not set the radiance.
            java.nio.file.Path comb=java.nio.file.Files.createTempFile("spectralgi-comb",".hdr");
            try (java.io.OutputStream out=java.nio.file.Files.newOutputStream(comb)) {
                out.write("#?RADIANCE\nFORMAT=32-bit_rle_rgbe\n\n-Y 128 +X 1024\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                byte[] row=new byte[1024*4];
                for(int x=0;x<1024;x++) {
                    boolean bright=(x&3)>=2;
                    row[4*x]=row[4*x+1]=row[4*x+2]=(byte)(bright?192:128); row[4*x+3]=(byte)(bright?130:129);
                }
                for(int y=0;y<128;y++) out.write(row);
            }
            NativeBridge.hdri(comb.toString());
            NativeBridge.reset();
            q=buffer(100);
            sheet(q,-40,40,0,0,-40,40,0,true);
            q.flip(); NativeBridge.section(0,0,0,q,1);
            double[] yaw=new double[2];
            for(int k=0;k<2;k++) {
                float[] down=wide(camera(0,2,.0001f,false,-1));
                down[15]=-1; down[14]=0; down[17]=1; down[29]=1; down[30]=(float)(k*2*Math.PI*2/1024);
                float[] img=reference(down,0,5,900);
                for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) yaw[k]+=img[4*(y*W+x)+1];
            }
            java.nio.file.Files.deleteIfExists(comb);
            System.out.printf("Striped HDRI rotated by 0.703 deg about the floor normal: floor ratio %.4f (oracle 1)%n",yaw[1]/yaw[0]);
            check(Math.abs(yaw[1]/yaw[0]-1)<.02,"Environment radiance must not come from the baked sampling table");
            // Reference accumulation averages one frozen scene: changing the wave phase restarts it.
            NativeBridge.reset();
            q=buffer(200);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-30,30,4,4,-30,30,3,true);
            q.flip(); NativeBridge.section(0,0,0,q,2);
            float[] pool=camera(0,6,.6f,false,0);
            reference(pool,1,5,96);
            pool[18]=9;
            float[] restarted=reference(pool,1,5,1);
            double count=restarted[4*(H/2*W+W/2)+3];
            System.out.printf("Reference history after a wave-phase change: %.0f frame(s) (must restart at 1)%n",count);
            check(count==1,"Reference accumulation must restart when the scene changes");
            // Reference + dispersion through a parallel slab: every band keeps one IOR for the whole path,
            // so each RGB channel is transmitted alike (no (n_c/n_green)^2 residue, exit stays parallel).
            double[][] band=new double[2][3];
            for(int withSlab=0;withSlab<2;withSlab++) {
                NativeBridge.reset();
                NativeBridge.atlas(2,1,white);
                q=buffer(400);
                // The lamp lights the floor below the slab; only the camera's view crosses the slab.
                sheet(q,-40,40,0,0,-40,40,0,true);
                sheet(q,1.5f,4.5f,1,1,-1.5f,1.5f,5|(24<<8),false);
                if(withSlab==1) { sheet(q,-40,40,2,2,-40,40,1,true); sheet(q,-40,40,1.5f,1.5f,-40,40,1,false); }
                int quads=q.position()/100; q.flip(); NativeBridge.section(0,0,0,q,quads);
                float[] look=camera(0,3,.3f,false,-1);
                look[17]=0;
                float[] img=reference(look,1|4,5,700);
                for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) for(int ch=0;ch<3;ch++) band[withSlab][ch]+=img[4*(y*W+x)+ch];
            }
            double tr=band[1][0]/band[0][0], tg=band[1][1]/band[0][1], tb=band[1][2]/band[0][2];
            System.out.printf("Parallel slab, reference + dispersion: transmission R %.4f G %.4f B %.4f%n",tr,tg,tb);
            check(Math.abs(tr/tg-1)<.03 && Math.abs(tb/tg-1)<.03,"A parallel slab must transmit every band alike");
            // A lamp quad that is neither a parallelogram nor planar (like flowing lava): light sampling
            // must sample the two triangles the BVH traces, so both strategies agree.
            NativeBridge.reset();
            NativeBridge.atlas(2,1,white);
            q=buffer(200);
            sheet(q,-40,40,0,0,-40,40,0,true);
            u=.75f;
            vertex(q,-1.5f,3,-1.5f); vertex(q,1.5f,3,-1.5f); vertex(q,.5f,2.7f,1.5f); vertex(q,-.5f,3,1.5f);
            q.putInt(5|(24<<8));
            q.flip(); NativeBridge.section(0,0,0,q,2);
            float[] skew=camera(.6f,1.6f,.5f,false,-1);
            skew[17]=0;
            double trapezoid=total(reference(skew,1,5,1500),reference(skew,1|64,5,1500),1);
            System.out.printf("Non-parallelogram, non-planar lamp: NEE+MIS / BSDF-only %.4f%n",trapezoid);
            check(Math.abs(trapezoid-1)<.02,"Light sampling must use the emitter's real triangles");
            // Far from the world origin (x = 1,000,000) the same scene must render the same: the floating
            // origin keeps device coordinates small (ray offsets, float spacing, light matching).
            double[] place=new double[2], directOnly=new double[2];
            int[] lamps=new int[2];
            for(int far=0;far<2;far++) {
                NativeBridge.reset();
                NativeBridge.origin(far*1_000_000.0,0);
                NativeBridge.atlas(2,1,white);
                q=buffer(300);
                sheet(q,-7,7,0,0,-7,7,0,true);
                sheet(q,-1.5f,1.5f,3,3,-1.5f,1.5f,5|(24<<8),false);
                sheet(q,-.5f,.5f,1.2f,1.2f,-.5f,.5f,0,true);
                q.flip(); NativeBridge.section(far*62500,0,0,q,3);
                float[] img=reference(night,1,5,900);
                lamps[far]=NativeBridge.lightCount();
                for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) place[far]+=img[4*(y*W+x)+1];
                // Direct light only (GI off): this is where a lamp missing from the light table shows.
                float[] directImage=frames(night,0,5,600);
                for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) directOnly[far]+=directImage[4*(y*W+x)+1];
            }
            NativeBridge.origin(0,0);
            System.out.printf("Same scene at x = 1e6 (floating origin) / at the origin: %.4f, direct only %.4f, lamps in the light table %d / %d%n",
                              place[1]/place[0],directOnly[1]/directOnly[0],lamps[1],lamps[0]);
            check(lamps[0]==1 && lamps[1]==1,"The lamp must be in the light table at any world position");
            check(Math.abs(place[1]/place[0]-1)<.02 && Math.abs(directOnly[1]/directOnly[0]-1)<.02,"Rendering must not depend on the world position");
            // Sun on a floor under flat water: light sampling (refracted cone) and the BSDF path leaving
            // through the surface describe the same light; real time must count it once. Reference mode
            // counts it only through BSDF hits. Direct light, sun only.
            NativeBridge.reset();
            NativeBridge.atlas(2,1,white);
            scene(true,false);
            float[] diverEye=camera(0,3.5f,1.75f,true,-1);
            // A refracted solar disc subtends only ~1.25e-5 of the cosine
            // hemisphere. At 3k frames a single low-count reference gave
            // 1.176 while 12 independent batches gave 1.018. Use a fixed 4x
            // budget and keep the same threshold. Reset both histories.
            float[] sunLive=snapshots(diverEye,16,5,24);
            scene(true,false);
            double once=total(sunLive,reference(diverEye,16,5,12000),1);
            System.out.printf("Sun under flat water, real time / reference (BSDF hits only): %.4f%n",once);
            check(Math.abs(once-1)<.15,"Sunlight through the water surface must be counted once");
            // Sky light through a thin film 8 blocks up, in haze: light samples that pass the film must
            // see the same open haze layer as escaping BSDF rays (not the remaining 312-block range).
            NativeBridge.reset();
            NativeBridge.atlas(2,1,white);
            q=buffer(200);
            sheet(q,-60,60,0,0,-60,60,0,true);
            sheet(q,-60,60,8,8,-60,60,7,false);
            q.flip(); NativeBridge.section(0,0,0,q,2);
            float[] filmEye=wide(camera(0,3,.5f,false,-1));
            filmEye[17]=0; filmEye[31]=.02f;
            double film=total(reference(filmEye,1,5,1500),reference(filmEye,1|64,5,1500),1);
            System.out.printf("Sky through a film in haze: NEE+MIS / BSDF-only %.4f%n",film);
            check(Math.abs(film-1)<.03,"Shadow rays and escaping rays must use the same haze depth");
            // A lamp farther than the light table reaches (48 blocks from the camera), GI off: the
            // terminal BSDF sample must still find it, matching the same floor seen from nearby.
            NativeBridge.reset();
            NativeBridge.atlas(2,1,white);
            q=buffer(200);
            sheet(q,-40,100,0,0,-40,40,0,true);
            sheet(q,63,66,3,3,-1.5f,1.5f,5|(24<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,2);
            float[] farEye=camera(60,60,.04f,false,-1), nearEye=camera(60,20,.04f*3,false,-1);   // same floor footprint (distance 60 vs 20)
            farEye[17]=0; nearEye[17]=0;
            double seenFar=0, seenNear=0;
            float[] farImage=snapshots(farEye,0,5,24);
            int farLamps=NativeBridge.lightCount();
            float[] nearImage=snapshots(nearEye,0,5,24);
            int nearLamps=NativeBridge.lightCount();
            for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) { seenFar+=farImage[4*(y*W+x)+1]; seenNear+=nearImage[4*(y*W+x)+1]; }
            System.out.printf("Lamp outside the light table, GI off: far / near %.4f (lamps in table %d / %d)%n",seenFar/seenNear,farLamps,nearLamps);
            check(farLamps==0 && nearLamps==1,"Test setup: the lamp must be outside the table only from far away");
            check(Math.abs(seenFar/seenNear-1)<.05,"Every light needs a sampling strategy at the last vertex");
            // Camera under water looking up at a lamp through the flat surface: the real-time path splits
            // the surface deterministically (plus one scatter-only start) and absorbs analytically; it must
            // agree with the reference path, which tosses a coin at the surface.
            NativeBridge.reset();
            q=buffer(300);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-40,40,4,4,-40,40,3,true);
            sheet(q,-1.5f,1.5f,7,7,-1.5f,1.5f,5|(24<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,3);
            float[] splitUpCam=camera(.2f,2.5f,.6f,true,-1);
            splitUpCam[4]=1; splitUpCam[17]=0;
            double splitUp=total(snapshots(splitUpCam,1,12,24),reference(splitUpCam,1,12,1500),1);
            System.out.printf("Lamp seen from under water, real time / reference: %.4f%n",splitUp);
            check(Math.abs(splitUp-1)<.04,"The split water surface must match the stochastic interface");
            // Camera above a parallel glass slab looking at the floor below it: the closed-form slab of the
            // real-time path against the reference path, which refracts or reflects at every face.
            NativeBridge.reset();
            q=buffer(400);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-40,40,2,2,-40,40,1,true);
            sheet(q,-40,40,1.5f,1.5f,-40,40,1,false);
            sheet(q,-1.5f,1.5f,4,4,-1.5f,1.5f,5|(24<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,4);
            float[] slabCam=camera(.6f,3,.6f,false,-1);
            slabCam[17]=0;
            double slabView=total(snapshots(slabCam,1,12,24),reference(slabCam,1,12,3000),1);
            System.out.printf("Floor seen through a glass slab, real time / reference: %.4f%n",slabView);
            check(Math.abs(slabView-1)<.05,"The closed-form slab must match the stochastic interfaces");
            // An unmasked lamp emits from every texel a path can hit, also where the texture's alpha is
            // low: light sampling must see the same radiance (left half: white texel with alpha 0).
            NativeBridge.reset();
            NativeBridge.atlas(2,1,white);
            q=buffer(200);
            sheet(q,-40,40,0,0,-40,40,0,true);
            u=.25f; vertex(q,-1.5f,3,-1.5f); u=.75f; vertex(q,1.5f,3,-1.5f); vertex(q,1.5f,3,1.5f); u=.25f; vertex(q,-1.5f,3,1.5f);
            q.putInt(5|(24<<8));
            q.flip(); NativeBridge.section(0,0,0,q,2);
            float[] alphaCam=camera(.6f,1.6f,.5f,false,-1);
            alphaCam[17]=0;
            double alphaLamp=total(reference(alphaCam,1,5,1500),reference(alphaCam,1|64,5,1500),1);
            System.out.printf("Unmasked lamp with low-alpha texels: NEE+MIS / BSDF-only %.4f%n",alphaLamp);
            check(Math.abs(alphaLamp-1)<.03,"Light sampling and hits must see the same emitted radiance");
            // Inside glass, 41.258 degrees from the exit face's normal: past green's and blue's critical
            // angles (41.188, 41.061) but not red's (41.328). Red must still leave: (1-F) n^2 of the lamp.
            NativeBridge.reset();
            q=buffer(300);
            sheet(q,-40,40,0,0,-40,40,1,false);
            sheet(q,-40,40,2,2,-40,40,1,true);
            sheet(q,-40,40,2.5f,2.5f,-40,40,5|(4<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,3);
            double exitAngle=Math.toRadians(41.258), nRed=1.51432;
            float[] inside=camera(0,1,.0002f,false,-1);
            inside[3]=(float)Math.sin(exitAngle); inside[4]=(float)Math.cos(exitAngle);
            inside[6]=0; inside[8]=1; inside[9]=-inside[4]; inside[10]=inside[3]; inside[11]=0; inside[17]=0;
            float[] leaving=render(inside,4);
            float[] bare=camera(0,2.2f,.0002f,false,-1);
            bare[4]=1; bare[17]=0;
            float[] bareLamp=render(bare,4);
            double cosI=Math.cos(exitAngle), sinT=nRed*Math.sin(exitAngle), cosT=Math.sqrt(1-sinT*sinT);
            double rs=(nRed*cosI-cosT)/(nRed*cosI+cosT), rp=(cosI-nRed*cosT)/(cosI+nRed*cosT);
            double redExpected=(1-.5*(rs*rs+rp*rp))*nRed*nRed*Math.exp(-.008/cosI);
            double red=total(leaving,bareLamp,0), stray=(total(leaving,bareLamp,1)+total(leaving,bareLamp,2))/Math.max(red,1e-9);
            System.out.printf("Glass to air at 41.258 deg: red / lamp %.4f (Fresnel %.4f), green+blue / red %.4f%n",red,redExpected,stray);
            check(Math.abs(red/redExpected-1)<.06 && stray<.02,"Total reflection must be decided per band");
            // Night: the moon's mirror image in flat water, seen within 0.03 degrees of the mirror direction.
            // The reflected camera path never sees the key light's disc itself (the glossy highlight replaces
            // it), so the highlight must exist for the moon as it does for the sun.
            scene(true,false);
            double moonAngle=Math.toRadians(40);
            float[] moonCam=camera(0,6,.0005f,false,-1);
            moonCam[3]=(float)Math.sin(moonAngle); moonCam[4]=-(float)Math.cos(moonAngle);
            moonCam[6]=0; moonCam[8]=1; moonCam[9]=(float)Math.cos(moonAngle); moonCam[10]=(float)Math.sin(moonAngle); moonCam[11]=0;
            moonCam=wide(moonCam);
            moonCam[14]=-(float)Math.sin(moonAngle); moonCam[15]=-(float)Math.cos(moonAngle); moonCam[17]=0; moonCam[24]=1;
            float[] moonlit=frames(moonCam,0,5,64);
            scene(true,false);      // a fresh scene: the temporal history of the moonlit frames must not leak in
            moonCam[24]=0;
            float[] moonless=frames(moonCam,0,5,64);
            double mirrored=0,dark=0;
            for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) { mirrored+=moonlit[4*(y*W+x)+1]; dark+=moonless[4*(y*W+x)+1]; }
            int roi=(H-2*(H/5))*(W-2*(W/5));
            System.out.printf("Moon mirrored in flat water: mean green radiance with the moon %.5f, without %.5f%n",mirrored/roi,dark/roi);
            check(mirrored>20*dark && mirrored>0,"The moon's reflection in water must not be dropped");
            // Three different transmissive blocks stacked face to face (red glass, ice, blue glass). The
            // game draws two coplanar quads on each shared face; Contacts marks them as the mod does.
            // Seen straight through, the stack must transmit Fresnel x Beer of its real layers, whichever
            // of the two quads comes first: no layer of air between them, no medium left behind in the air below.
            NativeBridge.reset();
            NativeBridge.atlas(2,1,white);
            q=buffer(100);
            sheet(q,-.5f,.5f,0,0,-.5f,.5f,5|(4<<8),true);
            q.flip(); NativeBridge.section(0,0,0,q,1);
            float[] stackCam=camera(0,6,.02f,false,-1);
            stackCam[17]=0;
            float[] stackLamp=render(stackCam,0);
            final int redGlass=2|(0xd03030<<8), blueGlass=2|(0x3030d0<<8), iceBlock=6;
            double nGlass=1.51852, nIce=1.3098, airGlass=Math.pow((nGlass-1)/(nGlass+1),2), glassIce=Math.pow((nGlass-nIce)/(nGlass+nIce),2);
            double strong=-Math.log(.15+.845*0x30/255.0), weak=-Math.log(.15+.845*0xd0/255.0);
            double[] layers={weak+.060+strong,strong+.025+strong,strong+.010+weak};
            for(int order=0;order<2;order++) {
                NativeBridge.reset();
                q=buffer(700);
                sheet(q,-.5f,.5f,0,0,-.5f,.5f,5|(4<<8),true);
                sheet(q,-40,40,2,2,-40,40,redGlass,false);
                if(order==0) sheet(q,-40,40,2.5f,2.5f,-40,40,redGlass,true);
                sheet(q,-40,40,2.5f,2.5f,-40,40,iceBlock,false);
                if(order==1) sheet(q,-40,40,2.5f,2.5f,-40,40,redGlass,true);
                if(order==0) sheet(q,-40,40,3,3,-40,40,iceBlock,true);
                sheet(q,-40,40,3,3,-40,40,blueGlass,false);
                if(order==1) sheet(q,-40,40,3,3,-40,40,iceBlock,true);
                sheet(q,-40,40,3.5f,3.5f,-40,40,blueGlass,true);
                q.flip();
                Contacts.Index faces=new Contacts.Index();
                Contacts.add(faces,q,7,0);
                Contacts.mark(q,faces,null);
                NativeBridge.section(0,0,0,q,7);
                float[] live=render(stackCam,0), exact=reference(stackCam,16,5,400);
                double worst=0;
                StringBuilder line=new StringBuilder();
                for(int ch=0;ch<3;ch++) {
                    double law=Math.pow(1-airGlass,2)*Math.pow(1-glassIce,2)*Math.exp(-.5*layers[ch]);
                    double shown=total(live,stackLamp,ch), converged=total(exact,stackLamp,ch);
                    worst=Math.max(worst,Math.max(Math.abs(shown/law-1),Math.abs(converged/law-1)));
                    line.append(String.format(" %s %.4f / %.4f / %.4f",ch==0?"R":ch==1?"G":"B",shown,converged,law));
                }
                System.out.printf("Red glass, ice, blue glass in contact (quad order %d), real time / reference / Fresnel-Beer:%s%n",order,line);
                check(worst<.03,"Adjacent transmissive blocks must act as one interface per shared face");
            }
            // A lamp seen obliquely through a thick glass slab, and a ceiling-wide lamp above one: light
            // sampling must connect along the refracted path (the light crosses the slab 0.3 block away
            // from the straight line at 55 degrees), with the matching density on both MIS sides.
            for(int wide=0;wide<2;wide++) {
                NativeBridge.reset();
                q=buffer(400);
                sheet(q,-60,60,0,0,-60,60,0,true);
                sheet(q,-60,60,2.5f,2.5f,-60,60,1,true);
                sheet(q,-60,60,1.5f,1.5f,-60,60,1,false);
                if(wide==1) sheet(q,-40,40,4.5f,4.5f,-40,40,5|(24<<8),false);
                else sheet(q,4.5f,7.5f,4.5f,4.5f,-1.5f,1.5f,5|(24<<8),false);
                q.flip(); NativeBridge.section(0,0,0,q,4);
                float[] oblique=camera(.6f,1.2f,.6f,false,-1);
                oblique[17]=0;
                double through=total(snapshots(oblique,0,5,24),snapshots(oblique,64,5,48),1);
                System.out.printf("Floor under a 1-block glass slab, %s: light sampling+MIS / BSDF-only %.4f%n",wide==1?"lamp 80 blocks wide":"lamp 6 blocks to the side",through);
                check(Math.abs(through-1)<.04,"Lamp connections through a slab must follow the refracted path");
            }
            System.out.println("PASS: production OptiX path, photon energy, water caustics, prism dispersion, total internal reflection, MIS, last-bounce weights, slab and water connections, haze, motion sharpness, lamp occlusion, environment rotation, reference restart, band consistency, triangle emitters, far coordinates, underwater sun, shadow haze, terminal coverage, first-interface split, lamp texels, per-band total reflection, moon glitter, shared faces, refracted lamp connections.");
        } finally { NativeBridge.close(); }
    }
}
