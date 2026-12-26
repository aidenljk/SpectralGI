import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A submerged camera looking at a diffuse bed. A ray to a suspended
 * particle can point straight into the underwater image of the sun. */
public final class SunlitBedTest {
    static final int W=96, H=64, N=W*H;
    static final int FRAMES=256, INDIRECT=1, REUSE_INDIRECT=512;
    static ByteBuffer buffer(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    static float[] tank(float depth) {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,buffer(4).putInt(0,-1));
        ByteBuffer q=buffer(200);
        for(int i=0;i<2;i++) {
            for(int v=0;v<4;v++) q.putFloat(v<2?-40:40).putFloat(i*depth)
                    .putFloat(v==1 || v==2?40:-40).putFloat(.5f).putFloat(.5f).putInt(i==0?0xffeeeeee:-1);
            q.putInt(i==0?0:3);
        }
        NativeBridge.section(0,0,0,q.flip(),2);
        float[] c=new float[32]; c[1]=.12f; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.04f; c[13]=(float)W/H; c[15]=1; c[18]=-1; c[23]=192; c[27]=1;
        return Environment.from(c).sun(.6f,.8f,0,1,0).sky(true,2.2f)
                .naturalWater(true).night(0,0).aerialPerspective(false).snapshot();
    }
    record Result(double mean,double cv,double largest,double tail) {}
    static Result sample(float depth,int flags) throws Exception {
        float[] c=tank(depth);
        long start=System.nanoTime();
        while(!NativeBridge.prepareLive(flags,GraphicsProgram.EMPTY,true)) {
            if(System.nanoTime()-start>300_000_000_000L) throw new AssertionError("Live pipeline timeout");
            Thread.sleep(8);
        }
        var data=buffer(16*N);
        var f=data.asFloatBuffer();
        double total=0, sq=0, max=0, tail=0;
        for(int i=-8;i<FRAMES;i++) {
            NativeBridge.renderAt(0,W,H,c,flags,2,0,3);
            if(i<0)continue;
            NativeBridge.readLinear(data.clear());
            for(int j=0;j<N;j++) {
                double y=.2126*f.get(4*j)+.7152*f.get(4*j+1)+.0722*f.get(4*j+2);
                if(!Double.isFinite(y) || y<0)throw new AssertionError("bad radiance "+y);
                total+=y; sq+=y*y;
                max=Math.max(max,y);
                if(y>20)tail+=y;
            }
        }
        double avg=total/(N*FRAMES);
        Result stats=new Result(avg,Math.sqrt(Math.max(0,sq/(N*FRAMES)-avg*avg))/avg,max,tail/total);
        System.out.printf(Locale.ROOT,"depth %.3f flags %d mean %.8f cv %.5g max %.7g tail %.5g%n",
                depth,flags,stats.mean,stats.cv,stats.largest,stats.tail);
        return stats;
    }
    public static void main(String[] args) throws Exception {
        if(!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))throw new AssertionError("raw walk required");
        NativeBridge.load();
        try {
            for(float depth:new float[]{2,8,14}) {
                Result a=sample(depth,INDIRECT);
                Result b=sample(depth,INDIRECT|REUSE_INDIRECT);
                // A change to proposal density must preserve the mean and avoid
                // the heavy tail seen when the first GI candidate is excluded.
                if(!(a.mean>0) || !(Math.abs(b.mean/a.mean-1)<.03) || !(b.cv<1.5*a.cv+.08))
                    throw new AssertionError("depth "+depth+" GI scatter "+a+" vs "+b);
            }
            System.out.println("PASS suspended particles and indirect reservoirs");
        } finally {NativeBridge.close();}
    }
}
