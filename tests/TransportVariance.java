import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** Replay a captured camera on the live pipeline. Measure the signed
 * one-frame estimator, including negative primary contributions, before
 * any temporal or display processing. SPECTRALGI_READ_SAMPLE=1 required.
 * Use a separate process per variant to reset the frame sequence. */
public final class TransportVariance {
    static final int W = Integer.getInteger("width", 256), H = Integer.getInteger("height", 144);
    static final int N = W * H, FRAMES = Integer.getInteger("frames", 256);
    static final int FLAGS = Integer.getInteger("flags", 1 | 4 | NativeBridge.SPECTRAL_WALK);
    static final int DEPTH = Integer.getInteger("bounces", 12);
    static final int GRID = Integer.getInteger("grid", 320);
    static final int[] PERIOD = {1, 4, 16, 64};

    static final class Moment {
        final int period;
        final double[] y = new double[N], u = new double[N], v = new double[N];
        double energy, chroma;
        Moment(int period) { this.period = period; }
        void add(int i, double l, double b, double r) {
            y[i] += l;
            u[i] += b;
            v[i] += r;
        }
        void end(int frame) {
            if (frame % period != 0) return;
            double scale = 1. / (period * (double)FRAMES);
            for (int i = 0; i < N; i++) {
                energy += y[i]*y[i]*scale;
                chroma += (u[i]*u[i] + v[i]*v[i])*scale;
                y[i] = u[i] = v[i] = 0;
            }
        }
    }

    // Overlapping exponential histories avoid a favourable alignment
    // of the 4 / 16 frame boxes with an antithetic or scrambled sequence.
    // Drop five time constants after starting each static replay.
    static final class History {
        final int period;
        final double[] y,b,my,mb;
        double totalY,totalB;
        History(int pixels,int period) {
            this.period=period;
            y=new double[pixels]; b=new double[pixels];
            my=new double[pixels]; mb=new double[pixels];
        }
        void add(int i,int frame,double raw,double bounded) {
            double mix=frame==1?1.:1./period;
            y[i]+=(raw-y[i])*mix;
            b[i]+=(bounded-b[i])*mix;
            int n=frame-5*period;
            if(n<=0) return;
            double u=y[i]-my[i],v=b[i]-mb[i];
            my[i]+=u/n; mb[i]+=v/n;
            totalY+=u*(y[i]-my[i]); totalB+=v*(b[i]-mb[i]);
        }
        void report(int frames,int pixels,int side) {
            int n=frames-5*period;
            if(n<2) return;
            double scale=1./((n-1.)*pixels);
            System.out.printf("HISTORY %d period=%d powerY=%.10g powerB=%.10g%n",
                    side,period,totalY*scale,totalB*scale);
        }
    }

    // Variance of the block sum divided by the sum of pixel variances.
    // Independent pixels have ratio 1 at every scale. A shared random
    // decision can reduce individual variance but raise this ratio.
    // Also report a bounded signal to reduce sensitivity to rare sun hits.
    static final class Footprint {
        final int w,h;
        final double[] y,b,meanY,meanB;
        int samples;
        double totalY,totalB;
        final Footprint next;
        final History[] histories;
        Footprint(int w,int h,int side) {
            this.w=w;
            this.h=h;
            y=new double[w*h]; b=new double[w*h];
            meanY=new double[w*h]; meanB=new double[w*h];
            histories=side<8?new History[0]:new History[]{new History(w*h,4),new History(w*h,16)};
            next=side>=16 || w*h==1?null:new Footprint((w+1)/2,(h+1)/2,side*2);
        }
        void end() {
            double inv=1./++samples;
            for(int row=0;row<h;row++) for(int x=0;x<w;x++) {
                int i=row*w+x;
                double raw=y[i],bounded=b[i];
                double ry=raw-meanY[i],rb=bounded-meanB[i];
                meanY[i]+=ry*inv; meanB[i]+=rb*inv;
                totalY+=ry*(raw-meanY[i]); totalB+=rb*(bounded-meanB[i]);
                for(var history:histories) history.add(i,samples,raw,bounded);
                if(next!=null) {
                    int k=(row>>1)*next.w+(x>>1);
                    next.y[k]+=raw; next.b[k]+=bounded;
                }
                y[i]=b[i]=0;
            }
            if(next!=null) next.end();
        }
        void report(int frames) {
            if(frames<2 || frames!=samples) throw new IllegalArgumentException("Footprint needs multiple frames");
            double base=totalY/(frames-1), bounded=totalB/(frames-1);
            int side=1;
            for(Footprint p=this;p!=null;p=p.next) {
                double fy=p.totalY/(frames-1);
                double fb=p.totalB/(frames-1);
                System.out.printf("SPACE %d powerY=%.10g powerB=%.10g ratioY=%.7f ratioB=%.7f%n",side,
                        fy/(w*h),fb/(w*h),base>0?fy/base:0,bounded>0?fb/bounded:0);
                for(var history:p.histories) history.report(frames,w*h,side);
                side*=2;
            }
        }
    }

    static void measure(Path file, long first) throws Exception {
        SceneSnapshot scene = SceneSnapshot.load(file);
        float[] camera = scene.camera.clone();
        camera[13] = W/(float)H;
        camera[27] = 1;
        int natural = Integer.getInteger("naturalWater", -1);
        if (natural >= 0 && camera.length >= 128)
            camera[32] = (int)camera[32] & ~131072 | (natural & 1) << 17;
        scene.uploadRealtime();
        int begin = Integer.getInteger("skip", 0);
        ByteBuffer samples = ByteBuffer.allocateDirect(N*16).order(ByteOrder.nativeOrder());
        double[] rgb = new double[3*N], totals = new double[3], times = new double[FRAMES];
        Moment[] moments = Arrays.stream(PERIOD).filter(k -> FRAMES % k == 0 && FRAMES > k)
                .mapToObj(Moment::new).toArray(Moment[]::new);
        Moment mean = new Moment(FRAMES);
        var space=Boolean.getBoolean("footprint")?new Footprint(W,H,1):null;
        double gain=scene.exposure>0?scene.exposure:1;
        long negatives = 0;
        double energy = 0, peak = 0;
        int brightest = 0, at = 0;
        // Optional spatial diagnostics. Preserve double precision for dark
        // corners next to a solar image, without retaining individual films.
        double[] square = Boolean.getBoolean("varianceMap") ? new double[3*N] : null;
        for (int frame = 1 - begin; frame <= FRAMES; frame++) {
            double ms = NativeBridge.renderAt(0, W, H, camera, FLAGS, DEPTH, GRID, scene.cameraMedium);
            if (frame < 1) continue;
            times[frame-1] = ms;
            NativeBridge.readLinear(samples);
            for (int i = 0; i < N; i++) {
                double r = samples.getFloat(i*16), g = samples.getFloat(i*16+4), b = samples.getFloat(i*16+8);
                if (!Double.isFinite(r+g+b)) throw new AssertionError("Non-finite sample " + i);
                rgb[3*i] += r; rgb[3*i+1] += g; rgb[3*i+2] += b;
                if (Math.min(r, Math.min(g, b)) < 0) negatives++;
                double y = .2126*r + .7152*g + .0722*b;
                energy += y;
                if (y>peak) { peak = y; brightest = i; at = frame+begin; }
                if (square!=null) {
                    square[3*i] += y*y;
                    square[3*i+1] += (b-g)*(b-g)+(r-g)*(r-g);
                    square[3*i+2] = Math.max(square[3*i+2],y);
                }
                if(space!=null) {
                    space.y[i]=y;
                    space.b[i]=y/(1+Math.abs(y)*gain);
                }
                mean.add(i, y, b-g, r-g);
                for (Moment m : moments) m.add(i, y, b-g, r-g);
            }
            if(space!=null) space.end();
            for (Moment m : moments) m.end(frame);
        }
        mean.end(FRAMES);
        double count = (double)FRAMES*N;
        for (int i = 0; i < rgb.length; i++) {
            rgb[i] /= FRAMES;
            totals[i%3] += rgb[i]/N;
        }
        String name = file.getFileName().toString().replaceFirst("[.]sgscene$", "");
        Arrays.sort(times);
        System.out.printf("MEAN %s %dx%d n=%d flags=%d p50=%.4f rgb=%.9f,%.9f,%.9f Y=%.9f peak=%.5f neg=%.5f%n",
                name, W, H, FRAMES, FLAGS, times[FRAMES/2], totals[0], totals[1], totals[2],
                energy/count, peak, negatives/count);
        for (Moment m : moments) {
            // Unbiased variance across non-overlapping temporal blocks. For a correlated
            // sequence this measures residual granularity, not independent repetitions.
            double scale = FRAMES / ((FRAMES - m.period) * (double)N);
            System.out.printf("BLOCK %d varY=%.10g varC=%.10g%n", m.period,
                    Math.max(0, (m.energy-mean.energy)*scale), Math.max(0, (m.chroma-mean.chroma)*scale));
        }
        if(space!=null) {
            System.out.printf("SPACE_SCALE %.9g grid=%d%n",gain,GRID);
            space.report(FRAMES);
        }
        if (square!=null) {
            // call includes warm-up and starts at 1 for each file. The device
            // seeds from its zero-based launch index across all files.
            System.out.printf("PEAK %s call=%d x=%d y=%d Y=%.8g deviceFrame=%d%n",
                    name,at,brightest%W,brightest/W,peak,(first + at - 1) & 0x7fffffffL);
            ByteBuffer packed=ByteBuffer.allocate(N*12).order(ByteOrder.LITTLE_ENDIAN);
            for(int i=0;i<3*N;i+=3) {
                double r=rgb[i], g=rgb[i+1], b=rgb[i+2];
                double y=.2126*r+.7152*g+.0722*b, c=(b-g)*(b-g)+(r-g)*(r-g);
                packed.putFloat((float)Math.max(0,(square[i]-FRAMES*y*y)/(FRAMES-1)));
                packed.putFloat((float)Math.max(0,(square[i+1]-FRAMES*c)/(FRAMES-1)));
                packed.putFloat((float)square[i+2]);
            }
            Files.write(Path.of(name+".variance.f32"),packed.array());
        }
        if (Boolean.getBoolean("raw")) {
            ByteBuffer packed = ByteBuffer.allocate(N*12).order(ByteOrder.LITTLE_ENDIAN);
            for (double x : rgb) packed.putFloat((float)x);
            Files.write(Path.of(name+".f32"), packed.array());
        }
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        if (args.length == 0 || W < 8 || H < 8 || (long)W*H > (1<<24) || FRAMES < 2)
            throw new IllegalArgumentException("Supply captures, image size and at least two frames");
        if (!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalArgumentException("Set SPECTRALGI_READ_SAMPLE=1 for pre-history samples");
        NativeBridge.load();
        try {
            long first = 0;
            int warm = Integer.getInteger("skip", 0);
            if (warm < 0 || warm > Integer.MAX_VALUE - FRAMES) throw new IllegalArgumentException("Invalid skip");
            for (String file : args) {
                measure(Path.of(file), first);
                first += FRAMES + warm;
            }
        } finally { NativeBridge.close(); }
    }
}
