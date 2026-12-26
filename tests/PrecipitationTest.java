import dev.spectralgi.*;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.PrecipitationField;
import dev.spectralgi.api.Lens;
import dev.spectralgi.api.RayScene;
import java.nio.*;
import java.nio.file.*;
import java.util.Locale;

/** Determinism, visibility, floating origin and offline delivery of the airborne detector layer. */
public final class PrecipitationTest {
    static final int W=480,H=270,N=W*H;
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void plane(ByteBuffer q,float y) {
        for(int i=0;i<4;i++) q.putFloat(i<2?-32:32).putFloat(y).putFloat(i==0||i==3?-32:32)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(0);
    }
    static SceneSnapshot scene(float precipitation, float clock, boolean covered, int origin) {
        SceneSnapshot s=new SceneSnapshot();
        s.width=W; s.height=H; s.exposure=1;
        s.atlasW=s.atlasH=1;
        s.atlas=memory(4).putInt(0,-1);
        var q=memory(200);
        plane(q,0);
        if (covered) plane(q,26);
        s.sections.add(new SceneSnapshot.Section(0,0,0,q.position()/100,q.flip()));
        float[] c=s.camera; c[0]=-origin; c[1]=1.75f; c[5]=1; c[6]=-1; c[10]=1; c[12]=.59f;
        c[13]=(float)W/H; c[15]=1; c[17]=1; c[18]=clock; c[23]=96; c[25]=1;
        s.originX=origin;
        s.camera=Environment.from(c).weather(precipitation,0,0,1).precipitation(true,1)
                .wind(.25f,5f).waves(true,1).snapshot();
        return s;
    }
    static FloatBuffer layer(SceneSnapshot scene) { return layer(scene,Lens.PINHOLE); }
    static FloatBuffer layer(SceneSnapshot scene,Lens lens,float... exposure) {
        NativeBridge.offlineReset();
        NativeBridge.offlineOrigin(scene.originX,scene.originZ);
        NativeBridge.offlineAtlas(1,1,scene.atlas);
        var section=scene.sections.getFirst();
        NativeBridge.offlineSection(0,0,0,section.quads(),section.count());
        float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,0,.025f,.75f,.3f,
                0,0,0,0,0,lens.focus(),lens.fNumber(),lens.sensorWidth(),lens.blades(),lens.bladeAngle(),lens.squeeze(),0};
        if(exposure.length==2) {
            settings=java.util.Arrays.copyOf(settings,36);
            settings[34]=exposure[0];
            settings[35]=exposure[1];
        }
        NativeBridge.offlineBegin(W,H,settings,scene.camera,null,true);
        var layer=memory(16*N);
        if(NativeBridge.offlinePrecipitation(layer)) {
            var f=layer.asFloatBuffer();
            for(int i=0;i<N;i++) {
                if (!(f.get(4*i)>=0 && f.get(4*i+1)>=0 && f.get(4*i+2)>=0 && f.get(4*i+3)>=0 && f.get(4*i+3)<=1))
                    throw new AssertionError("invalid integral "+i+" radiance "+f.get(4*i)+" alpha "+f.get(4*i+3));
            }
        }
        return layer.asFloatBuffer();
    }
    static float[] mask(SceneSnapshot scene) {
        return alpha(layer(scene));
    }
    static float[] alpha(FloatBuffer buffer) {
        if(buffer==null) throw new AssertionError("missing precipitation");
        float[] result=new float[N];
        for(int i=0;i<N;i++) result[i]=buffer.get(i*4+3);
        return result;
    }
    // Two complementary half-height walls very close to the eye. At a
    // long exposure a single streak can cross the midline by many pixels.
    // A centre visibility test can both leak and erase a visible tip.
    static SceneSnapshot halfWall(float weather,float time,boolean lower) {
        SceneSnapshot scene=scene(weather,time,false,0);
        ByteBuffer q=memory(300);
        plane(q,0);
        for(int face=0;face<2;face++) {
            for(int i=0;i<4;i++) {
                int j=face==0?i:(4-i)&3;
                boolean top=j==1||j==2;
                float y=lower?(top?1.75f:-12f):(top?12f:1.75f);
                q.putFloat(j<2?-5:5).putFloat(y).putFloat(.25f)
                        .putFloat(.5f).putFloat(.5f).putInt(-1);
            }
            q.putInt(0);
        }
        scene.sections.clear();
        scene.sections.add(new SceneSnapshot.Section(0,0,0,3,q.flip()));
        return scene;
    }
    static void silhouette(float weather) {
        double clear=0,blocked=0,lost=0;
        for(int j=0;j<4;j++) {
            float t=17+j*.1927f;
            float[] open=alpha(layer(scene(weather,t,false,0),Lens.PINHOLE,.05f,0f));
            for(boolean lower:new boolean[]{true,false}) {
                float[] masked=alpha(layer(halfWall(weather,t,lower),Lens.PINHOLE,.05f,0f));
                for(int i=0;i<N;i++) {
                    if((i/W<H/2)==lower) blocked+=masked[i];
                    else {
                        clear+=open[i];
                        lost+=Math.abs(masked[i]-open[i]);
                    }
                }
            }
        }
        System.out.printf(Locale.ROOT,"half wall %.0f open %.4f blocked %.7g changed %.7g%n",
                          weather,clear,blocked,lost);
        if(!(clear>1 && blocked==0 && lost<1e-5*clear))
            throw new AssertionError("Precipitation through a wall or clipped on the open side");
    }

    static double variation(float[] a) {
        double sum=0;
        for(int y=1;y<H;++y) for(int x=1;x<W;++x) {
            int i=y*W+x;
            sum+=Math.abs(a[i]-a[i-1])+Math.abs(a[i]-a[i-W]);
        }
        return sum/(mean(a)*N);
    }
    static float[] exposure(double clock, float duration) {
        var s=scene(1,(float)clock,false,0);
        s.camera=Environment.from(s.camera).wind(0,0).snapshot();
        return alpha(layer(s,Lens.PINHOLE,duration,(float)(clock-(float)clock)));
    }
    static SceneSnapshot zones(int left,int right,int origin) {
        var s=scene(0,17,false,origin);
        byte[] cells=new byte[PrecipitationField.SIZE];
        for(int i=0;i<cells.length;i++) cells[i]=(byte)((i&15)<8?left:right);
        var field=new PrecipitationField(-3.75f-origin,-3.75f,-3.75f,.5f,cells);
        s.camera=Environment.from(s.camera).precipitationField(field).snapshot();
        return s;
    }
    static void localChecks() throws Exception {
        float[] rain=mask(scene(1,17,false,0)),snow=mask(scene(-1,17,false,0));
        float[] uniformRain=mask(zones(1,1,0)),uniformSnow=mask(zones(2,2,0));
        if(difference(rain,uniformRain)!=0 || difference(snow,uniformSnow)!=0 || mean(mask(zones(0,0,0)))!=0)
            throw new AssertionError("Homogeneous region or lattice identity");
        float[] wet=mask(zones(1,0,0)),cold=mask(zones(0,2,0));
        SceneSnapshot both=zones(1,2,0);
        float[] mixed=mask(both);
        double left=0,right=0,delta=0;
        for(int i=0;i<N;i++) {
            if(i%W<W/2) left+=wet[i];
            else right+=cold[i];
            delta+=Math.abs(mixed[i]-(1.-(1.-wet[i])*(1.-cold[i])));
        }
        delta/=N*mean(mixed);
        double shift=difference(mixed,mask(zones(1,2,1024)));
        double api;
        try(var rays=RayScene.open(both)) {
            api=difference(mixed,alpha(rays.precipitation(W,H)));
        }
        Path file=Path.of("regional.sgscene");
        both.camera=GraphicsProgram.compile("spectralgi 1\npost=value").apply(both.camera);
        both.save(file);
        double saved=difference(mixed,mask(SceneSnapshot.load(file)));
        double back=difference(snow,mask(scene(-1,17,false,0)));
        left/=mean(wet)*N;
        right/=mean(cold)*N;
        System.out.printf(Locale.ROOT,"regional rain %.7g snow %.7g L1 %.7g rebase %.7g API %.7g saved %.7g leak %.5g %.5g%n",
                mean(wet),mean(cold),delta,shift,api,saved,left,right);
        if(!(delta<1e-5 && shift<.002 && api<1e-6 && saved<1e-6 && back==0 && left<.07 && right<.07 &&
                mean(wet)>.25*mean(rain) && mean(cold)>.25*mean(snow)))
            throw new AssertionError("Mixed precipitation, orientation or frame state");
    }
    static void shutterChecks() {
        // Near midnight a float spans four strata. Keep the low clock
        // bits when positioning fine particles in the falling lattice.
        double centre=86399.75;
        float t=1f/512;
        float[] single=exposure(centre,9*t);
        float[] sum=new float[N],twice=new float[N];
        for(int k=-4;k<=4;k++) {
            float[] a=exposure(centre+k*t,t),b=exposure(centre+k*t,9*t);
            for(int i=0;i<N;i++) {
                sum[i]+=a[i]/9;
                twice[i]+=b[i]/9;
            }
        }
        float[] still=exposure(centre,0);
        double correct=difference(single,sum), overlap=difference(single,twice);
        double paused=variation(still)/variation(single);
        var ordinary=scene(1,(float)centre,false,0);
        ordinary.camera=Environment.from(ordinary.camera).wind(0,0).shutter(9*t).snapshot();
        double reset=difference(single,mask(ordinary));
        System.out.printf(Locale.ROOT,"shutter L1 %.6g repeated %.6g still %.5g reset %.7g%n",correct,overlap,paused,reset);
        if(!(correct<.10 && overlap>correct*2 && paused>1.1 && reset==0))
            throw new AssertionError("simulation clock or stratum width");
    }
    static void lensChecks(int kind) {
        SceneSnapshot s=scene(kind,17,false,0);
        Lens lens=new Lens(1,1,65,7,17,.8f);
        float[] pinhole=mask(s),open=alpha(layer(s,lens));
        float[] rotated=alpha(layer(s,lens.aperture(7,17+360f/7,.8f)));
        double energy=mean(open)/mean(pinhole), sharpness=variation(open)/variation(pinhole);
        double spin=difference(open,rotated);
        double api;
        try(RayScene rays=RayScene.open(s,RayScene.Options.DEFAULT,lens)) {
            api=difference(open,alpha(rays.precipitation(W,H)));
        }
        // A vertical flag one millimetre in front of the pupil obscures
        // approximately half of every defocused particle. Blurring a
        // pinhole image would leave one side of the frame nearly empty.
        var q=memory(200);
        plane(q,0);
        for(int i=0;i<4;i++) q.putFloat(i<2?-32:0).putFloat(i==0||i==3?-32:32).putFloat(.001f)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(0);
        s.sections.clear();
        s.sections.add(new SceneSnapshot.Section(0,0,0,2,q.flip()));
        float[] flagged=alpha(layer(s,lens));
        double left=0,right=0,l0=0,r0=0;
        for(int i=0;i<N;i++) {
            if(i%W<W/2) { left+=flagged[i]; l0+=open[i]; }
            else { right+=flagged[i]; r0+=open[i]; }
        }
        double flag=mean(flagged)/mean(open);
        System.out.printf(Locale.ROOT,"pupil %d energy %.6g variation %.5f rotation %.6g API %.6g flag %.5f (%.5f, %.5f)%n",
                kind,energy,sharpness,spin,api,flag,left/l0,right/r0);
        if(!(energy>.85 && energy<1.15 && sharpness<.9 && spin<1e-3 && api<1e-6))
            throw new AssertionError("pupil integration");
        if(!(flag>.40 && flag<.60 && left/l0>.35 && left/l0<.65 && right/r0>.35 && right/r0<.65))
            throw new AssertionError("pupil occlusion");
    }
    static void wall(ByteBuffer q,float z,boolean inside,int material) {
        for(int i=0;i<4;i++) {
            int k=inside?i:3-i;
            q.putFloat(k<2?-32:32).putFloat(k==0||k==3?-32:32).putFloat(z)
             .putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        q.putInt(material);
    }
    static double[] window(int kind,int material,boolean blocked,boolean wet) {
        var s=scene(kind,17,false,0);
        var q=memory(600);
        plane(q,0);
        // No particles inside, even for an open window. All visible
        // precipitation has a centre behind the exterior wall.
        for(int i=0;i<4;i++) q.putFloat(i<2?-32:32).putFloat(26).putFloat(i==0||i==3?-32:1)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        q.putInt(0);
        if(material>=0) {
            wall(q,.37f,true,material);
            wall(q,.98f,false,material);
        }
        if(blocked) wall(q,.995f,true,0);
        s.sections.clear();
        s.sections.add(new SceneSnapshot.Section(0,0,0,q.position()/100,q.flip()));
        s.camera=Environment.from(s.camera).wind((float)(-Math.PI/2),8).wetSurfaces(wet).snapshot();
        var pixels=layer(s);
        double[] means=new double[4];
        for(int i=0;i<4*N;++i) means[i&3]+=pixels.get(i)/N;
        return means;
    }
    static void windows(int kind) {
        var sky=window(kind,-1,false,false);
        var clear=window(kind,1,false,false);
        var stained=window(kind,0x7f000002,false,false);
        var wet=window(kind,1,false,true);
        var wall=window(kind,1,true,false);
        double fraction=clear[3]/sky[3], tint=(stained[0]/clear[0])/(stained[1]/clear[1]);
        System.out.printf(Locale.ROOT,"window %d open %.7g clear %.7g (%.5f) wet %.7g stained R/G %.4f blocked %.8g%n",
                kind,sky[3],clear[3],fraction,wet[3],tint,wall[3]);
        if(!(sky[3]>0 && fraction>.45 && fraction<1.35 && tint>1.6 && wall[3]==0))
            throw new AssertionError("window layer visibility or tint");
        if(kind<0 ? wet[3]!=clear[3] : !(wet[3]>clear[3]*.45 && wet[3]<clear[3]*.997))
            throw new AssertionError("wet window mask");
    }
    static double mean(float[] a) { double r=0; for(float v:a)r+=v; return r/N; }
    static double difference(float[] a,float[] b) {
        double r=0;for(int i=0;i<N;i++) r+=Math.abs(a[i]-b[i]);return r/(mean(a)*N);
    }
    // Check actual RGBA8 after the CUDA display pass, not just the linear detector buffer.
    static int[] sky(int kind,int flags) {
        float[] c=Environment.from(scene(kind,17,false,0).camera).sky(true,2.2f).snapshot();
        c[1]=72; c[4]=.6f; c[5]=.8f; c[10]=.8f; c[11]=-.6f; c[27]=1;
        NativeBridge.render(0,W,H,c,flags,4,0);
        ByteBuffer bytes=memory(4*N);
        NativeBridge.readback(bytes);
        int[] image=new int[N]; bytes.asIntBuffer().get(image);
        return image;
    }
    static void verifyWind(int kind) {
        var s=scene(kind,17,false,0);
        var env=Environment.from(s.camera);
        float[] base=mask(s);
        // Layers advect at integer percentages of wind velocity. Count
        // an integer number of cell-field periods in every layer.
        double period=1048576.*100;
        double x=env.cloudDisplacementX(), z=env.cloudDisplacementZ();
        s.camera=env.cloudDisplacement(x+23*period,z-17*period).snapshot();
        double wrapped=difference(base,mask(s));
        s.camera=env.cloudDisplacement(x,z).snapshot();
        s.camera[18]+=86400;
        double day=difference(base,mask(s));
        if(!(day<.00005)) throw new AssertionError("daily wrap "+day);
        // Freeze horizontal motion. A jump across midnight should
        // move the particles by one frame, without re-seeding them.
        s.camera[18]=86400-1f/128;
        float[] before=mask(s);
        s.camera[18]=0;
        float[] centre=mask(s);
        s.camera[18]=1f/128;
        float[] after=mask(s);
        double a=difference(centre,before),b=difference(centre,after);
        System.out.printf(Locale.ROOT,"fall %d day %.7f wrap %.6f next %.6f%n",kind,day,a,b);
        if(!(a>0 && b>0 && a/b>.73 && a/b<1.37)) throw new AssertionError("vertical wrap");
        s.camera=env.cloudDisplacement(x+23*period,z-17*period+1.5).snapshot();
        double changed=difference(base,mask(s));
        System.out.printf(Locale.ROOT,"wind %d repeat %.7f shifted %.5f%n",kind,wrapped,changed);
        if (!(wrapped<.002 && changed>.2)) throw new AssertionError("detached wind layer");
    }
    static void verifyDisplay() {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,memory(4).putInt(0,-1));
        for(int flags:new int[]{1,9}) verifyDisplay(flags);
    }
    static void verifyDisplay(int flags) {
        int[] base=sky(0,flags);
        for(int kind:new int[]{1,-1}) {
            int[] pixels=sky(kind,flags);
            int changed=0,black=0;
            for(int i=0;i<N;i++) {
                int initial=(base[i]>>>8)&255, after=(pixels[i]>>>8)&255;
                if(Math.abs(after-initial)>1) changed++;
                if(initial>48 && after<initial/4) black++;
            }
            System.out.println("display "+kind+" changed "+changed+" crushed "+black);
            if(changed<30 || black>0) throw new AssertionError("Invalid display composition");
        }
    }
    static void photo(SceneSnapshot s) throws Exception {
        Path file=Path.of("storm.sgscene").toAbsolutePath(); s.save(file);
        var job=new RenderQueue.Job(); job.id="storm"; job.scene=file; var settings=new java.util.Properties();
        settings.setProperty("samples","16"); settings.setProperty("integrator","PATH");
        settings.setProperty("denoiser","NONE"); settings.setProperty("png","true");
        settings.setProperty("width",String.valueOf(W)); settings.setProperty("height",String.valueOf(H));
        job.settings=OfflineSettings.load(settings);
        RenderQueue.renderPhoto(job);
        Path dir=Path.of("spectralgi/renders/storm");
        for(String name:new String[]{"beauty.exr","weather.exr","composite.exr","final.png"})
            if(Files.size(dir.resolve(name))<256) throw new AssertionError(name);
    }
    // An opaque, two-sided shutter closer than the nearest particle.
    // The two openings are complementary. Test both light leaking into
    // the closed half and drops incorrectly lost in the open half.
    static void foreground(float weather) {
        double total=0,covered=0,lost=0;
        for(int frame=0;frame<3;frame++) {
            float clock=17+frame*.1927f;
            SceneSnapshot s=scene(weather,clock,false,0);
            float[] open=alpha(layer(s,Lens.PINHOLE,.05f,0));
            for(int lower=0;lower<=1;lower++) {
                ByteBuffer q=memory(300);
                plane(q,0);
                float y0=lower!=0?-12:s.camera[1],y1=lower!=0?s.camera[1]:12;
                for(int face=0;face<2;face++) {
                    for(int i=0;i<4;i++) {
                        int j=face==0?i:(4-i)&3;
                        q.putFloat(j<2?-5:5).putFloat(j==1||j==2?y1:y0).putFloat(.25f)
                                .putFloat(.5f).putFloat(.5f).putInt(-1);
                    }
                    q.putInt(0);
                }
                s.sections.set(0,new SceneSnapshot.Section(0,0,0,3,q.flip()));
                float[] part=alpha(layer(s,Lens.PINHOLE,.05f,0));
                for(int j=0;j<N;j++) {
                    if((j/W<H/2)==(lower!=0)) covered+=part[j];
                    else { lost+=Math.abs(part[j]-open[j]); total+=open[j]; }
                }
            }
        }
        System.out.printf(Locale.ROOT,"Foreground %.0f leakage %.8g visible error %.8g%n",
                weather,covered/total,lost/total);
        if(!(total>0 && covered==0 && lost/total<.0001))
            throw new AssertionError("Precipitation behind a foreground edge");
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            if(Boolean.getBoolean("fieldOnly")) {
                localChecks();
                System.out.println("PASS precipitation field");
                return;
            }
            if(!Boolean.getBoolean("lensOnly") && !Boolean.getBoolean("windowsOnly")) {
                localChecks();
                shutterChecks();
                foreground(1);
                foreground(-1);
                if(Boolean.getBoolean("shutterOnly")) return;
            }
            if(!Boolean.getBoolean("windowsOnly")) {
                lensChecks(1);
                lensChecks(-1);
                if(Boolean.getBoolean("lensOnly")) return;
            }
            windows(1);
            windows(-1);
            if(Boolean.getBoolean("windowsOnly")) return;
            verifyDisplay();
            verifyWind(1);
            verifyWind(-1);
            silhouette(1);
            silhouette(-1);
            var base=scene(1,17,false,0);
            var rain=mask(base);
            double repeat=difference(rain,mask(base)),move=difference(rain,mask(scene(1,17.05f,false,0)));
            double shift=difference(rain,mask(scene(1,17,false,1024)));
            double roof=mean(mask(scene(1,17,true,0))),snow=mean(mask(scene(-1,17,false,0)));
            var submerged=scene(1,17,false,0);submerged.camera[19]=1;
            System.out.printf(Locale.ROOT,"rain %.6f snow %.6f roof %.6f repeat %.7f motion %.5f rebase %.6f%n",
                    mean(rain),snow,roof,repeat,move,shift);
            if (!(mean(rain)>.0001 && mean(rain)<.25 && snow>.0001 && roof==0 && repeat==0 && move>.35 &&
                    shift<.002 && mean(mask(submerged))==0 && mean(mask(scene(0,17,false,0)))==0))
                throw new AssertionError("Detector response");
            photo(base);
            System.out.println("PASS precipitation");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
