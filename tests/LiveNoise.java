package dev.spectralgi;

import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.HeightFog;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.PriorityQueue;

/** Measure raw live radiance in groups of 1, 2, 4 and 8 static frames.
 * Compare the same scene order, image dimensions and frame count between builds.
 * By default read raw radiance. With -Ddisplay=true, measure normalized
 * display codes after DLSS Quality and 48 warmup frames instead.
 * Add -Dclassic=true for the native-resolution display without DLSS.
 * Use -Dfog=density,baseY,falloff,g for a controlled height profile or
 * -Dfog=off to remove it. -DfogVolumes takes the same world coordinates as
 * --fog-volumes. Omitted properties preserve the captured layers.
 * -Dsubsurface=0..1 controls spatial scattering.
 * -Dbubbles=falls,wake and -DbubbleVolumes accept the corresponding CLI values.
 * Reference flags are allowed only with the raw one-sample readback.
 * -Dskip=512 advances the stream before scoring a separate interval.
 * -Dtiming=true includes per-frame native GPU timings for that interval.
 * -Dregion=x,y,width,height measures a bottom-left output rectangle
 * without changing camera projection or the pixels being rendered. */
public final class LiveNoise {
    static final boolean DISPLAY=Boolean.getBoolean("display"), CLASSIC=Boolean.getBoolean("classic");
    static final int WIDTH=Integer.getInteger("width",224), HEIGHT=Integer.getInteger("height",126);
    record Region(int x,int y,int width,int height) {
        static Region read(String s) {
            if (s==null) return new Region(0,0,WIDTH,HEIGHT);
            String[] p=s.split(",",-1);
            if (p.length!=4) throw new IllegalArgumentException("Expected x,y,width,height");
            return new Region(Integer.parseInt(p[0]), Integer.parseInt(p[1]),
                    Integer.parseInt(p[2]), Integer.parseInt(p[3]));
        }
        Region {
            if (x<0 || y<0 || width<1 || height<1 || x>WIDTH-width || y>HEIGHT-height)
                throw new IllegalArgumentException("Region outside the film");
        }
        int index(int i) { return (i/width+y)*WIDTH+x+i%width; }
    }
    static final Region REGION=Region.read(System.getProperty("region"));
    static final int PIXELS=REGION.width*REGION.height, FRAMES=Integer.getInteger("frames",512);
    static final int BOUNCES=Integer.getInteger("bounces",5), LEVELS=4;
    static final int SKIP=Integer.getInteger("skip",0);
    static final int FLAGS=Integer.getInteger("flags",1|4|8|NativeBridge.SPECTRAL_WALK|NativeBridge.SPECTRAL_BALANCED);

    // Store statistics for each half separately. A bright sample cannot
    // set the brightness scale used to score its own half of the run.
    static final class Moments {
        final double[] rgb=new double[3*PIXELS];
        final double[] y2=new double[PIXELS], rgb2=new double[PIXELS];
        void put(int i,int n,double r,double g,double b) {
            double dr=r-rgb[i*3], dg=g-rgb[i*3+1], db=b-rgb[i*3+2];
            double dy=.2126*dr+.7152*dg+.0722*db, weight=(n-1.)/n;
            rgb[i*3]+=dr/n; rgb[i*3+1]+=dg/n; rgb[i*3+2]+=db/n;
            y2[i]+=weight*dy*dy;
            rgb2[i]+=weight*(dr*dr+dg*dg+db*db)/3;
        }
        double y(int i) { return .2126*rgb[3*i]+.7152*rgb[3*i+1]+.0722*rgb[3*i+2]; }
        double meanY() {
            double sum=0;
            for(int i=0;i<PIXELS;i++) sum+=y(i);
            return sum/PIXELS;
        }
    }

    static void report(int block,Moments a,Moments b) {
        int count=FRAMES/(2*block);
        double floorA=.05*a.meanY(), floorB=.05*b.meanY();
        if(!(floorA>0 && floorB>0)) throw new AssertionError("Unlit segment");
        double y=0,rgb=0,relativeY=0,relativeRGB=0;
        double[] pixels=new double[PIXELS];
        for(int i=0;i<PIXELS;i++) {
            double x=Math.max(floorA,a.y(i)), z=Math.max(floorB,b.y(i));
            y+=a.y2[i]+b.y2[i];
            rgb+=a.rgb2[i]+b.rgb2[i];
            relativeY+=a.y2[i]/(z*z)+b.y2[i]/(x*x);
            pixels[i]=a.rgb2[i]/(z*z)+b.rgb2[i]/(x*x);
            relativeRGB+=pixels[i];
        }
        double n=2.*(count-1);
        Arrays.sort(pixels);
        System.out.printf(Locale.ROOT,"%d,%.9g,%.9g,%.9g,%.9g,%.9g,%.9g%n",
                block,(a.meanY()+b.meanY())*.5,y/n/PIXELS,rgb/n/PIXELS,
                relativeY/n/PIXELS,relativeRGB/n/PIXELS,pixels[(int)Math.ceil(.95*PIXELS)-1]/n);
    }

    // Optional diagnostics use a fixed-size heap, never an image sequence.
    record Peak(int frame,int pixel,double y,double r,double g,double b) implements Comparable<Peak> {
        public int compareTo(Peak other) { return Double.compare(y,other.y); }
    }
    static void run(Path path) throws Exception {
        int peaks = Integer.getInteger("peaks",0);
        if (peaks < 0 || peaks > 256) throw new IllegalArgumentException("Expected 0..256 peaks");
        var brightest = new PriorityQueue<Peak>();
        SceneSnapshot scene=SceneSnapshot.load(path);
        String fog = System.getProperty("fog");
        if (fog != null) scene.camera = Environment.from(scene.camera).heightFog(HeightFog.parse(fog)).snapshot();
        String volumes = System.getProperty("fogVolumes");
        if (volumes != null) scene.camera = Environment.from(scene.camera)
                .fogVolumes(FogVolume.parse(volumes, scene.originX, scene.originZ)).snapshot();
        if (System.getProperty("subsurface") != null) {
            float amount = Float.parseFloat(System.getProperty("subsurface"));
            if (!(amount >= 0 && amount <= 1)) throw new IllegalArgumentException("Expected -Dsubsurface=0..1");
            scene.camera = Environment.from(scene.camera).subsurface(amount).snapshot();
        }
        String gains = System.getProperty("bubbles"), puffs = System.getProperty("bubbleVolumes");
        if (gains != null || puffs != null) {
            var env = Environment.from(scene.camera);
            var old = env.bubbles();
            var field = gains == null ? old : BubbleField.parse(gains);
            scene.camera = env.bubbles(field.withVolumes(puffs == null ? old.volumes()
                    : FogVolume.parse(puffs, scene.originX, scene.originZ))).snapshot();
        }
        scene.uploadRealtime();
        float[] camera=scene.camera.clone();
        camera[13]=(float)WIDTH/HEIGHT;
        camera[27]=scene.exposure;
        while(!NativeBridge.prepareLive(FLAGS,GraphicsProgram.embedded(camera),true)) Thread.sleep(8);
        int[] size=DISPLAY && !CLASSIC?NativeBridge.dlss(WIDTH,HEIGHT,2):new int[]{WIDTH,HEIGHT};
        if(size==null) throw new AssertionError(NativeBridge.dlssStatus());
        if(DISPLAY) {
            NativeBridge.look(0,0);
            for(int k=0;k<48;k++)
                NativeBridge.renderAt(0,size[0],size[1],camera,FLAGS,BOUNCES,320,scene.cameraMedium);
        }
        ByteBuffer data=ByteBuffer.allocateDirect(Math.multiplyExact(DISPLAY?4:16,Math.multiplyExact(WIDTH,HEIGHT))).order(ByteOrder.nativeOrder());
        for(int k=0;k<SKIP;k++)
            NativeBridge.renderAt(0,size[0],size[1],camera,FLAGS,BOUNCES,320,scene.cameraMedium);
        double[] gpu=Boolean.getBoolean("timing")?new double[FRAMES]:null;
        Moments[][] stats=new Moments[2][LEVELS];
        double[] sums=new double[(LEVELS-1)*PIXELS*3];
        for(int half=0;half<2;half++) {
            for(int j=0;j<LEVELS;j++) stats[half][j]=new Moments();
            for(int k=1;k<=FRAMES/2;k++) {
                double ms=NativeBridge.renderAt(0,size[0],size[1],camera,FLAGS,BOUNCES,320,scene.cameraMedium);
                if(gpu!=null) gpu[half*(FRAMES/2)+k-1]=ms;
                if(DISPLAY) {
                    if(NativeBridge.dlssActive()==CLASSIC) throw new AssertionError(NativeBridge.dlssStatus());
                    NativeBridge.readback(data.clear());
                } else NativeBridge.readLinear(data.clear());
                for(int i=0;i<PIXELS;i++) {
                    int offset=REGION.index(i);
                    double r,g,b;
                    if(DISPLAY) {
                        int c=data.getInt(offset*4);
                        r=(c&255)/255.; g=((c>>>8)&255)/255.; b=((c>>>16)&255)/255.;
                    } else {
                        r=data.getFloat(offset*16); g=data.getFloat(offset*16+4); b=data.getFloat(offset*16+8);
                    }
                    if(!Double.isFinite(r+g+b)) throw new AssertionError("Non-finite sample");
                    if(peaks>0) {
                        double y=.2126*r+.7152*g+.0722*b;
                        if(brightest.size()<peaks || y>brightest.peek().y) {
                            if(brightest.size()==peaks) brightest.remove();
                            brightest.add(new Peak(half*(FRAMES/2)+k-1,i,y,r,g,b));
                        }
                    }
                    for(int j=0;j<LEVELS;j++) {
                        int n=k>>j;
                        stats[half][j].put(i,n,r,g,b);
                        if(j==LEVELS-1) break;
                        int p=3*(PIXELS*j+i);
                        if((n&1)!=0) { sums[p]=r; sums[p+1]=g; sums[p+2]=b; break; }
                        r=.5*(r+sums[p]); g=.5*(g+sums[p+1]); b=.5*(b+sums[p+2]);
                    }
                }
            }
        }
        System.out.println("# "+path);
        for(int j=0;j<LEVELS;j++) report(1<<j,stats[0][j],stats[1][j]);
        if(gpu!=null) {
            Arrays.sort(gpu);
            if(!(gpu[0]>0 && Double.isFinite(gpu[FRAMES-1]))) throw new AssertionError("Invalid GPU duration");
            System.out.printf(Locale.ROOT,"# gpu_ms mean %.7g p50 %.7g p95 %.7g%n",
                    Arrays.stream(gpu).average().orElseThrow(),.5*(gpu[FRAMES/2-1]+gpu[FRAMES/2]),
                    gpu[(int)Math.ceil(.95*FRAMES)-1]);
        }
        while(!brightest.isEmpty()) {
            var p=brightest.remove();
            double control=stats[p.frame<FRAMES/2?1:0][0].y(p.pixel);
            System.out.printf(Locale.ROOT,"# peak frame %d xy %d %d Y %.6g other_half %.6g RGB %.6g %.6g %.6g%n",
                    SKIP+p.frame,REGION.index(p.pixel)%WIDTH,REGION.index(p.pixel)/WIDTH,p.y,control,p.r,p.g,p.b);
        }
    }

    public static void main(String[] args) throws Exception {
        if(args.length==0 || FRAMES<32 || FRAMES%16!=0 || SKIP<0 || SKIP>Integer.MAX_VALUE-FRAMES || WIDTH<1 || HEIGHT<1 ||
                (DISPLAY && (FLAGS&32)!=0) || ((FLAGS&NativeBridge.SPECTRAL_WALK)==0 &&
                (FLAGS&(NativeBridge.SPECTRAL_BALANCED|NativeBridge.SPECTRAL_FAST))!=0) ||
                (CLASSIC && !DISPLAY) || (DISPLAY?!CLASSIC && (FLAGS&8)==0:!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE"))))
            throw new IllegalArgumentException("Use SPECTRALGI_READ_SAMPLE=1 or -Ddisplay=true with DLSS flags or -Dclassic=true, "+
                    "live RGB or spectral flags, a positive size, "+
                    "frames in multiples of 16 (at least 32) and one or more scene files");
        NativeBridge.load();
        try {
            System.out.printf(Locale.ROOT,"# %d frames at %dx%d, flags %d, %d bounces%s%n",
                    FRAMES,WIDTH,HEIGHT,FLAGS,BOUNCES,DISPLAY?", display "+(CLASSIC?"classic":"DLSS Quality")+" warmup 48":"");
            if(SKIP>0) System.out.println("# skip "+SKIP);
            for (String key : new String[]{"fog", "fogVolumes", "bubbles", "bubbleVolumes", "subsurface"})
                if (System.getProperty(key)!=null) System.out.println("# "+key+" "+System.getProperty(key));
            if (System.getProperty("region")!=null)
                System.out.printf(Locale.ROOT, "# region %d,%d,%d,%d%n",REGION.x,REGION.y,REGION.width,REGION.height);
            System.out.println("frames,mean_Y,var_Y,var_RGB,rel_Y,rel_RGB,rel_RGB_p95");
            for(String arg:args) run(Path.of(arg));
        } finally {NativeBridge.close();}
    }
}
