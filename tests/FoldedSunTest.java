import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/** Compare the same pool, spectrum and wavelengths in two JVMs. One
 * proposal traces one direction, the other ranks a set before tracing.
 * Save only scalar statistics of the undenoised signed film. */
public final class FoldedSunTest {
    static final int W=80,H=48,N=W*H;
    static final int SAMPLES=Integer.getInteger("samples",160),RUNS=Integer.getInteger("runs",4);
    static final boolean REPORT=Boolean.getBoolean("reportOnly");
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static final ByteBuffer FILM=bytes(16*N),SQUARE=bytes(16*N);

    static void plane(ByteBuffer q,float y,int material) {
        for(int i=0;i<4;i++)
            q.putFloat(i<2?-60:60).putFloat(y).putFloat(i==0||i==3?-60:60)
                    .putFloat(material==0?.75f:.25f).putFloat(.5f).putInt(-1);
        q.putInt(material);
    }
    static float[] tank(int waves,int level,float sun) {
        var q=bytes(200);
        plane(q,0,0);
        plane(q,level,3);
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(2,1,bytes(8).putInt(0x00ffffff).putInt(0xffb9b9b9).flip());
        NativeBridge.offlineSection(0,0,0,q.flip(),2);
        float[] c=new float[32];
        c[1]=Math.min(8,level-.5f); c[4]=-1; c[6]=1; c[11]=-1; c[12]=.55f; c[13]=(float)W/H;
        c[14]=(float)Math.sqrt(1-sun*sun)*.938f;
        c[15]=sun; c[16]=(float)Math.sqrt(Math.max(0,1-sun*sun-c[14]*c[14]));
        c[17]=1; c[18]=31; c[19]=1; c[23]=128; c[27]=1;
        if(waves>0) c=Environment.from(c).waves(true,1.18f).waveSpectrum(waves>1).wind(.21f,4.25f).snapshot();
        return GraphicsProgram.compile("spectralgi 1\nsky=0\n").apply(c);
    }

    record Stats(double green,double cv2,double variance,double worst,double ms) {}
    static Stats measure(int waves,int level,float sun,int seed,boolean dispersion,boolean scatter) {
        float[] c=tank(waves,level,sun);
        float[] cfg={0,3,1,1,0,8,dispersion?1:0,dispersion?1:0,scatter?1:0,1,0,0,1,0,.012f,.5f,
                      0,0,0,.05f,.75f,.3f,0,3,0,0,0};
        double[] avg=new double[N],second=new double[N];
        double raw=0,peak=0,elapsed=0;
        for(int trial=-1;trial<RUNS;trial++) {
            cfg[17]=seed+4139*trial;
            NativeBridge.offlineBegin(W,H,cfg,c,null,true);
            if(trial<0) {
                NativeBridge.offlineRender(4,0,0,W,H);
                continue;
            }
            for(int i=0;i<SAMPLES;i+=16) elapsed+=NativeBridge.offlineRender(Math.min(SAMPLES-i,16),0,0,W,H);
            NativeBridge.offlineRead(FILM,SQUARE,null,null,null);
            for(int i=0;i<N;i++) {
                if(FILM.getFloat(16*i+12)!=SAMPLES) throw new AssertionError("incomplete film");
                double g=FILM.getFloat(16*i+4)/(double)SAMPLES;
                avg[i]+=g/RUNS;
                second[i]+=g*g/RUNS;
                raw+=SQUARE.getFloat(16*i+4)/((double)SAMPLES*RUNS*N);
                peak=Math.max(peak,g);
            }
        }
        double mean=0,variance=0;
        for(int i=0;i<N;i++) {
            mean+=avg[i]/N;
            variance+=(second[i]-avg[i]*avg[i])*RUNS/(RUNS-1)/N;
        }
        if(!Double.isFinite(mean+raw+variance) || !(mean>0 && variance>0)) throw new AssertionError("invalid film");
        return new Stats(mean,raw/(mean*mean)-1,variance/(mean*mean),peak/mean,elapsed/RUNS/SAMPLES);
    }

    static int improved;
    static void check(int wave,int depth,float elevation,int seed,boolean disp,boolean scatter,
                      DataInputStream control,DataOutputStream out) throws Exception {
        var x=measure(wave,depth,elevation,seed,disp,scatter);
        System.out.printf(Locale.ROOT,"wave %d h %d sun %.3f disp %b scatter %b green %.8f CV2 %.6g var %.6g peak %.5f ms %.5f",
                wave,depth,elevation,disp,scatter,x.green,x.cv2,x.variance,x.worst,x.ms);
        if(out!=null) {
            out.writeDouble(x.green);
            out.writeDouble(x.cv2);
            out.writeDouble(x.variance);
            System.out.println();
            return;
        }
        double old=control.readDouble(),cv=control.readDouble(),v=control.readDouble();
        double change=x.green/old-1,ratio=x.variance/v;
        double uncertainty=Math.sqrt((x.variance+v)/(N*RUNS));
        System.out.printf(Locale.ROOT," green %+.4f%% CV2 ratio %.5f variance ratio %.5f%n",100*change,x.cv2/cv,ratio);
        if(REPORT) return;
        if(wave==0 && (depth<=9 || elevation>=.73f)) {
            if(change!=0 || x.cv2!=cv || x.variance!=v) throw new AssertionError("inactive proposal changed the film");
        } else {
            if(Math.abs(change)>Math.max(.014,5*uncertainty)) throw new AssertionError("inconsistent energy");
            if(ratio<.65 && x.cv2<cv*.65) improved++;
        }
    }
    public static void main(String[] args) throws Exception {
        String guide=System.getenv("SPECTRALGI_WATER_GUIDE");
        if(args.length!=1 || !("5".equals(guide) || "7".equals(guide)) || SAMPLES<1 || RUNS<2)
            throw new IllegalArgumentException("Use tools/qa/validate.py gpu --only FoldedSunTest");
        Path stats=Path.of(args[0]);
        boolean first=guide.equals("5");
        NativeBridge.loadOffline();
        try(var out=first?new DataOutputStream(Files.newOutputStream(stats,StandardOpenOption.CREATE_NEW)):null;
            var in=first?null:new DataInputStream(Files.newInputStream(stats))) {
            int seed=Integer.getInteger("seed",11769);
            for(int i=0;i<3;i++) {
                check(i,2,.342f,seed+=6121,false,false,in,out);
                check(i,6,.8f,seed+=6121,false,false,in,out);
                check(i,16,.866f,seed+=6121,false,false,in,out);
                check(i,16,.50f,seed+=6121,false,false,in,out);
            }
            check(2,6,.8f,seed+=6121,true,false,in,out);
            check(2,16,.5f,seed+=6121,true,true,in,out);
            if(!first && !REPORT) {
                if(in.read()!=-1 || improved<8) throw new AssertionError("fold benefit count "+improved);
                System.out.println("PASS folded caustics, energy, variance and inactive controls");
            }
        } finally { NativeBridge.offlineClose(); }
    }
}
