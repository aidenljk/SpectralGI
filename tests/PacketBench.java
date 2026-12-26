import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.Lens;
import java.nio.*;
import java.nio.file.Path;
import java.util.*;

/** Independent raw-film repetitions. The GPU timer excludes scene setup, driver compilation and readback.
 *  Run in a scratch directory: -Dms=800 -Druns=6 PacketBench.java <snapshot> [...]
 *  -DfogVolumes uses the same world coordinates as LiveNoise. Omit to preserve the captured bank.
 *  -Dbubbles=falls,wake and -DbubbleVolumes use CLI syntax and coordinates.
 *  -Dsubsurface=0..1 controls spatial scattering. -Dpatches="x,y,w,h|x,y,w,h" reports linear RGB and standard errors.
 *  SPECTRALGI_PACKETS=0 selects the former visible-importance sampler in the same binary. */
public final class PacketBench {
    static final int W=Integer.getInteger("w",320), H=Integer.getInteger("h",180), N=W*H;
    static final int MODE=Integer.getInteger("mode",0), BATCH=MODE<2?8:1;
    static final int SPP=Integer.getInteger("spp",0), MS=Integer.getInteger("ms",800);
    static final int RUNS=Integer.getInteger("runs",6), START=Integer.getInteger("first",0);
    static final int IMAGES=Integer.getInteger("imageIterations",0), TILE_MODE=Integer.getInteger("adaptiveMode",0);
    static final int UPLOADS=Integer.getInteger("uploads",0);
    static final boolean CHECKSUM=Boolean.getBoolean("checksum");
    static final ByteBuffer FILM=ByteBuffer.allocateDirect(16*N).order(ByteOrder.LITTLE_ENDIAN);
    static final double[] Y={.2126,.7152,.0722};
    static double luma(double[] rgb,int i) {return rgb[i]*Y[0]+rgb[i+1]*Y[1]+rgb[i+2]*Y[2];}

    // Optional exact replay. Compare the six raw films, before any colour
    // transform or denoiser. Compare hashes only for deterministic path/branched
    // estimators. When light splats use atomics, compare the dumped sums numerically.
    static void checksums(Path path,int run) throws Exception {
        ByteBuffer[] buffers=new ByteBuffer[6];
        buffers[0]=FILM;
        for(int i=1;i<buffers.length;i++) buffers[i]=ByteBuffer.allocateDirect(N*16).order(ByteOrder.LITTLE_ENDIAN);
        NativeBridge.offlineRead(null,buffers[1],buffers[2],buffers[3],buffers[4]);
        NativeBridge.offlineReadSpecular(buffers[5]);
        String folder=System.getProperty("films");
        if(folder!=null) {
            var directory=java.nio.file.Files.createDirectories(Path.of(folder));
            String name=path.getParent().getFileName()+"-"+path.getFileName()+"-"+run+".f32";
            try(var out=java.nio.file.Files.newByteChannel(directory.resolve(name),
                    java.nio.file.StandardOpenOption.CREATE_NEW,java.nio.file.StandardOpenOption.WRITE)) {
                for(ByteBuffer buffer:buffers) {
                    ByteBuffer view=buffer.duplicate();
                    while(view.hasRemaining()) out.write(view);
                }
            }
        }
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        var all=new StringJoiner(" ");
        for(ByteBuffer b:buffers) {
            for(int i=0;i<4*N;i++) if(!Float.isFinite(b.getFloat(i*4)))
                throw new AssertionError("non-finite film value at "+i);
            digest.update(b.duplicate());
            all.add(HexFormat.of().formatHex(digest.digest()));
        }
        System.out.println("FILMS "+path.getFileName()+" "+run+" "+all);
    }

    // Optional streaming handoff to packets.py. The opposite pair of
    // independent runs supplies the denominator for each pixel. Keep
    // four double-precision sufficient statistics instead of the films.
    static final String PROFILE=System.getProperty("profilePrefix");
    static void profile(int index,double[] avg,double[] variance,double[] m2,double[] gap) throws Exception {
        var buf=ByteBuffer.allocate(32768).order(ByteOrder.LITTLE_ENDIAN);
        try(var file=java.nio.file.Files.newByteChannel(Path.of(PROFILE+index+".bin"),
                java.nio.file.StandardOpenOption.CREATE_NEW,java.nio.file.StandardOpenOption.WRITE)) {
            for(int i=0;i<N;i++) {
                int j=3*i;
                buf.putDouble(luma(avg,j)).putDouble(variance[i]/(RUNS-1))
                   .putDouble((m2[j]+m2[j+1]+m2[j+2])/(3.*(RUNS-1))).putDouble(gap[i]/(RUNS/2));
                if(!buf.hasRemaining() || i+1==N) {
                    buf.flip();
                    while(buf.hasRemaining()) file.write(buf);
                    buf.clear();
                }
            }
        }
    }

    static float option(String name,float fallback) {
        return Float.parseFloat(System.getProperty(name,Float.toString(fallback)));
    }

    static float[] camera(float[] settings) {
        if(!Boolean.parseBoolean(System.getProperty("waterDispersion","true"))) settings[7]=0;
        settings[15]=option("filterRadius",.5f);
        if(!(settings[15]>=.5f && settings[15]<=3))
            throw new IllegalArgumentException("Expected filterRadius in [0.5,3]");
        Lens lens=new Lens(option("focus",5),option("fNumber",0),option("sensor",36),
                Integer.getInteger("blades",0),option("rotation",0),option("squeeze",1));
        if(!lens.enabled()) return settings;
        float[] out=Arrays.copyOf(settings,34);
        out[27]=out[33]=lens.focus(); out[28]=lens.fNumber(); out[29]=lens.sensorWidth();
        out[30]=lens.blades(); out[31]=lens.bladeAngle(); out[32]=lens.squeeze();
        return out;
    }

    // Report means of signed linear radiance. Estimate the uncertainty
    // from independent renders of the entire patch. Neighbouring pixels
    // can be strongly correlated by a shared wavelength or light pass.
    static final class Patch {
        final int x,y,width,height;
        final double[] mean=new double[3], m2=new double[3];

        Patch(String text) {
            int[] p=Arrays.stream(text.split(",",-1)).mapToInt(Integer::parseInt).toArray();
            if(p.length!=4 || p[0]<0 || p[1]<0 || p[2]<=0 || p[3]<=0 || p[0]>W-p[2] || p[1]>H-p[3])
                throw new IllegalArgumentException("Expected x,y,width,height inside the raw film");
            x=p[0]; y=p[1]; width=p[2]; height=p[3];
        }

        void measure(int run) {
            double[] sum=new double[3];
            for(int row=y;row<y+height;++row) for(int col=x;col<x+width;++col) {
                int at=16*(row*W+col);
                double weight=FILM.getFloat(at+12);
                for(int k=0;k<3;++k) sum[k]+=FILM.getFloat(at+4*k)/weight;
            }
            for(int k=0;k<3;++k) {
                double delta=sum[k]/(width*height)-mean[k];
                mean[k]+=delta/(run+1);
                m2[k]+=delta*delta*run/(run+1);
            }
        }

        void report(Path path) {
            double n=RUNS*(double)(RUNS-1);
            System.out.printf(Locale.ROOT,
                    "PATCH %s %s xywh=%d,%d,%d,%d rgb=%.9g,%.9g,%.9g se=%.9g,%.9g,%.9g%n",
                    path.getParent().getFileName(),path.getFileName(),x,y,width,height,
                    mean[0],mean[1],mean[2],Math.sqrt(m2[0]/n),Math.sqrt(m2[1]/n),Math.sqrt(m2[2]/n));
        }
    }

    static void measure(Path path,int index) throws Exception {
        String areas=System.getProperty("patches");
        Patch[] patches=areas==null?new Patch[0]:
                Arrays.stream(areas.split("[|]",-1)).map(Patch::new).toArray(Patch[]::new);
        SceneSnapshot scene=SceneSnapshot.load(path);
        String volumes=System.getProperty("fogVolumes");
        if(volumes!=null) scene.camera=Environment.from(scene.camera)
                .fogVolumes(FogVolume.parse(volumes,scene.originX,scene.originZ)).snapshot();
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
        scene.uploadOffline();
        float[] c=scene.camera.clone();
        int geometry=Integer.getInteger("geometry",-1);
        if(geometry>=0) c=Environment.from(c).waterGeometry(geometry).snapshot();
        int spectrum = Integer.getInteger("waveSpectrum", -1);
        if (spectrum != -1) {
            if (spectrum < 0 || spectrum > 1 || c.length < 128 || ((int)c[32] & 4) == 0)
                throw new IllegalArgumentException("Use -DwaveSpectrum=0 or 1 with a wind-wave capture");
            c[32] = ((int)c[32] & ~16384) | (spectrum << 14);
        }
        int water = Integer.getInteger("naturalWater", -1);
        if (water != -1) {
            if (water < 0 || water > 1) throw new IllegalArgumentException("Use -DnaturalWater=0 or 1");
            if (c.length < 128) c = java.util.Arrays.copyOf(c, 128);
            c[32] = ((int)c[32] & ~131072) | (water << 17);
        }
        int diffuse = Integer.getInteger("roughDiffuse", -1);
        if (diffuse != -1) {
            if (diffuse < 0 || diffuse > 1) throw new IllegalArgumentException("Use -DroughDiffuse=0 or 1");
            if (c.length < 128) c = java.util.Arrays.copyOf(c, 128);
            c[32] = ((int)c[32] & ~65536) | (diffuse << 16);
        }
        c[13]=(float)W/H;
        float[] settings={0,3,1,1,0,8,1,1,1,1,0,0,1,0,.012f,.5f,0,19,
                MODE,.05f,.75f,.3f,0,scene.cameraMedium&65535,scene.cameraMedium>>>16,0,0};
        if(MODE==7) settings[25]=TILE_MODE;
        settings=camera(settings);
        if(System.getProperty("fogDensity")!=null) {
            settings[10]=Float.parseFloat(System.getProperty("fogDensity"));
            settings[11]=Float.parseFloat(System.getProperty("fogHeight",Float.toString(c[1])));
            settings[12]=Float.parseFloat(System.getProperty("fogFalloff","5"));
            settings[13]=Float.parseFloat(System.getProperty("fogG",".5"));
            if(!(settings[10]>=0 && settings[10]<=10 && Math.abs(settings[11])<=1.e6f &&
                 settings[12]>=.01f && settings[12]<=1.e6f && Math.abs(settings[13])<=.98f))
                throw new IllegalArgumentException("fog parameters");
        }
        if(MODE==1) { settings[3]=3; settings[4]=2; }
        if(Boolean.getBoolean("manifold")) settings[22]=1;
        if(CHECKSUM) {
            if(SPP<=0 || MODE>1 && System.getProperty("films")==null)
                throw new IllegalArgumentException("Use fixed -Dspp and specify -Dfilms=dir to compare atomic splats");
            NativeBridge.offlineFilm(-.17f,.23f,true);
        }
        double[] avg=new double[3*N], m2=new double[3*N], lum2=new double[N], chroma2=new double[N];
        // Relative pixel errors can down-weight an outlier through its own
        // sample mean. Also report absolute variance and independent frame means.
        double peak=Double.NEGATIVE_INFINITY, meanY=0, m2Y=0;
        StringJoiner frameMeans=Boolean.getBoolean("paired")?new StringJoiner(","):null;
        double[] previous=PROFILE==null?null:new double[N], gap=PROFILE==null?null:new double[N];
        long count=0,imageCount=0;
        double ms=0;
        for(int r=-1;r<RUNS;r++) {
            // An odd stride visits all exactly representable 24-bit seeds.
            settings[17]=(7549*(START+r+1)+97)&0xffffff;
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            double time=0;
            int it=0;
            do {
                time+=NativeBridge.offlineRender(BATCH,0,0,W,H);
                it+=BATCH;
                if(IMAGES>0 && r>=0 && it>64L+3L*IMAGES) throw new AssertionError("adaptive budget made no progress");
            } while(r<0?it<Math.max(2*BATCH,MODE==7?32:0)
                         :IMAGES>0?NativeBridge.offlinePasses()<IMAGES
                         :(SPP>0?it<SPP:time<MS)||(MODE==7 && it<32));
            if(r<0) {
                // Wall time includes host staging, acceleration structures, sky
                // and all GPU work through prepareOffline's stream fence. The
                // first upload and driver compilation are outside the timer.
                for(int u=0;u<UPLOADS;u++) {
                    long start=System.nanoTime();
                    scene.uploadOffline();
                    if(CHECKSUM) NativeBridge.offlineFilm(-.17f,.23f,true);
                    NativeBridge.offlineBegin(W,H,settings,c,null,true);
                    double elapsed=(System.nanoTime()-start)*1.e-6;
                    System.out.printf(Locale.ROOT,"SETUP %s %s upload=%d ms=%.3f%n",
                            path.getParent().getFileName(),path.getFileName(),u,elapsed);
                }
                continue;
            }
            NativeBridge.offlineRead(FILM,null,null,null,null);
            if(CHECKSUM) checksums(path,r);
            ms+=time;
            count+=it;
            int images=NativeBridge.offlinePasses();
            imageCount+=images;
            if(IMAGES>0 && IMAGES!=images) throw new AssertionError("image budget");
            double frameY=0;
            for(int i=0;i<N;i++) {
                int j=3*i;
                double n=FILM.getFloat(16*i+12);
                if(!(n>0)) throw new AssertionError("empty pixel "+i);
                if(MODE==7 && n!=images) throw new AssertionError("incomplete adaptive tile at "+i);
                double dr=FILM.getFloat(16*i)/n-avg[j];
                double dg=FILM.getFloat(16*i+4)/n-avg[j+1];
                double db=FILM.getFloat(16*i+8)/n-avg[j+2];
                double dy=Y[0]*dr+Y[1]*dg+Y[2]*db;
                double sampleY=dy+luma(avg,j);
                peak=Math.max(peak,sampleY);
                frameY+=sampleY;
                if(previous!=null) {
                    if((r&1)==0) previous[i]=sampleY;
                    else gap[i]+=Math.abs(sampleY-previous[i]);
                }
                if(!Double.isFinite(dy)) throw new AssertionError("non-finite");
                double k=(double)r/(r+1);
                m2[j]+=k*dr*dr; m2[j+1]+=k*dg*dg; m2[j+2]+=k*db*db;
                lum2[i]+=k*dy*dy;
                chroma2[i]+=k*((dr-dg)*(dr-dg)+(db-dg)*(db-dg))*.5;
                avg[j]+=dr/(r+1); avg[j+1]+=dg/(r+1); avg[j+2]+=db/(r+1);
            }
            for(Patch patch:patches) patch.measure(r);
            if(frameMeans!=null) frameMeans.add(Double.toString(frameY/N));
            double deltaY=frameY/N-meanY;
            meanY+=deltaY/(r+1);
            m2Y+=deltaY*(frameY/N-meanY);
        }
        double[] rgb=new double[3];
        for(int i=0;i<N*3;i++)rgb[i%3]+=avg[i]/N;
        double floor=.05*luma(rgb,0);
        if(!(floor>1e-10))throw new AssertionError("black frame");
        double y=0,c2=0,rgb2=0;
        double[] regional=new double[12];
        int[] area=new int[12];
        for(int i=0;i<N;i++) {
            int cell=(i/W*3/H)*4+(i%W)*4/W;
            regional[cell]+=luma(avg,3*i);
            area[cell]++;
            double l=Math.max(floor,luma(avg,3*i));
            double f=1./(l*l*N*(RUNS-1));
            y+=lum2[i]*f;
            c2+=chroma2[i]*f;
            rgb2+=(m2[3*i]+m2[3*i+1]+m2[3*i+2])*f/3;
        }
        if(PROFILE!=null) profile(index,avg,lum2,m2,gap);
        for(Patch patch:patches) patch.report(path);
        if(Boolean.getBoolean("moments")) {
            double scale=1./(N*(double)(RUNS-1)), varY=0, varC=0;
            for(int i=0;i<N;i++) { varY+=lum2[i]; varC+=chroma2[i]; }
            // Profile and regional statistics have consumed the per-pixel order.
            // Report influential pixels without dropping them from either metric.
            Arrays.sort(lum2);
            double top=0;
            for(int i=Math.max(0,N-10);i<N;++i) top+=lum2[i];
            System.out.printf(Locale.ROOT,
                    "MOMENTS %s varY=%.9g varC=%.9g peak=%.9g mean=%.9g se=%.9g images=%.6f top10Y=%.8g p999Y=%.8g%s%n",
                    path.getFileName(),varY*scale,varC*scale,peak,meanY,Math.sqrt(m2Y/(RUNS*(double)(RUNS-1))),
                    imageCount/(double)RUNS,varY>0?top/varY:0.,lum2[(int)(.999*(N-1))]/(RUNS-1),
                    frameMeans==null?"":" frames="+frameMeans);
        }
        var regions=new StringJoiner(",");
        for(int i=0;i<12;i++) regions.add(String.format(Locale.ROOT,"%.8g",regional[i]/area[i]));
        System.out.printf(Locale.ROOT,
                "MEASURE %s %s mode=%d runs=%d start=%d it=%.2f ms=%.2f rgb=%.7f,%.7f,%.7f relRGB=%.8f relY=%.8f relChroma=%.8f Y=%.8g regions=%s%n",
                path.getParent().getFileName(),path.getFileName(),MODE,RUNS,START,(double)count/RUNS,ms/RUNS,
                rgb[0],rgb[1],rgb[2],rgb2,y,c2,luma(rgb,0),regions);
    }
    public static void main(String[] args) throws Exception {
        if(IMAGES<0 || IMAGES>0 && (MODE!=7 || SPP!=0) || TILE_MODE<0 || TILE_MODE>5 || MODE!=7 && TILE_MODE!=0)
            throw new IllegalArgumentException("adaptive workload");
        if(W<4||H<3||args.length==0||RUNS<2||MS<1||UPLOADS<0||SPP<0||SPP%BATCH!=0)throw new IllegalArgumentException("workload");
        NativeBridge.loadOffline();
        try {for(int i=0;i<args.length;i++) measure(Path.of(args[i]).toAbsolutePath(),i);}
        finally {NativeBridge.offlineClose();}
    }
}
