import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** Independent benchmark with a neutral floor, a canopy of small area
 *  lights and optional black slats or two much brighter panels. Requires
 *  SPECTRALGI_READ_SAMPLE=1. All statistics precede the display curve. */
public final class LightArrayTest {
    static final int W=320,H=180,N=W*H;
    static final int FRAMES=Integer.getInteger("frames",320);
    static final int WARM=48+Integer.getInteger("offset",0);
    static ByteBuffer mem(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static final ByteBuffer film=mem(N*16);
    static void quad(ByteBuffer b,float x,float y,float z,float w,float d,int power,int tint) {
        for(int i=0;i<4;i++) {
            int j=power>0?i:(4-i)%4;
            b.putFloat(x+(j==1||j==2?w:0)).putFloat(y).putFloat(z+(j>=2?d:0));
            b.putFloat(.5f).putFloat(.5f).putInt(tint);
        }
        b.putInt(power>0?5|(1<<18)|(power<<19):0);
    }
    static void scene(int setting) {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,mem(4).putInt(0,-1));
        var b=mem(700*100);
        quad(b,-20,0,-20,40,40,0,0xffffff);
        if(setting==1) for(int i=-6;i<=6;i++) quad(b,2.16f*i-.4f,4.85f,-12,.88f,24,0,0);
        for(int z=-10;z<=10;z++) for(int x=-14;x<=14;x++) {
            int id=(z+10)*29+x+14;
            float width=.13f+.023f*(id%5);
            int power=setting==2 && x==11 && Math.abs(z)==1?3400:4+(id*131)%33;
            int tint=switch(id%3) {case 0->0xffd5ab;case 1->0xadc9ff;default->0xe2fcff;};
            quad(b,x-.5f*width,6+.23f*(id%6),z-.5f*width,width,width,power,tint);
        }
        int count=b.position()/100;
        NativeBridge.section(0,0,0,b.flip(),count);
    }
    static void trial(int setting,int flags) {
        scene(setting);
        float[] c=new float[32];
        c[1]=3.6f;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.87f;c[13]=(float)W/H;
        c[15]=-1;c[18]=-1;c[23]=48;c[27]=1;c[29]=1;
        double[] time=new double[FRAMES],mean=new double[N],group=new double[N];
        double scatter=0,groupSquares=0,peak=0;
        for(int frame=-WARM;frame<FRAMES;frame++) {
            double ms=NativeBridge.render(0,W,H,c,flags,6,0);
            if(frame<0) continue;
            time[frame]=ms;
            NativeBridge.readLinear(film);
            for(int i=0;i<N;i++) {
                int k=i*16;
                double y=film.getFloat(k)*.2126+film.getFloat(k+4)*.7152+film.getFloat(k+8)*.0722;
                if(!Double.isFinite(y)) throw new AssertionError("invalid radiance");
                double delta=y-mean[i];
                mean[i]+=delta/(frame+1);
                scatter+=delta*(y-mean[i]);
                peak=Math.max(peak,y);
                group[i]+=y/16;
                if((frame&15)==15) {
                    groupSquares+=group[i]*group[i];group[i]=0;
                }
            }
        }
        Arrays.sort(time);
        double y=Arrays.stream(mean).sum()/N;
        int groups=FRAMES/16;
        double v=0,left=0,right=0;
        for(int i=0;i<N;i++) {
            v+=mean[i]*mean[i];
            if(i%W<W/2) left+=mean[i]; else right+=mean[i];
        }
        double rms=Math.sqrt(scatter/(N*(FRAMES-1)))/y;
        double rms16=Math.sqrt((groupSquares-groups*v)/(N*(groups-1)))/y;
        if(!(y>.01 && rms>0 && rms16>0)) throw new AssertionError("invalid statistics");
        int count=NativeBridge.lightCount();
        if(count!=("0".equals(System.getenv("SPECTRALGI_LIGHT_TREE"))?256:609))
            throw new AssertionError("emitter count "+count);
        System.out.printf(Locale.ROOT,
            "ARRAY scene=%d flags=%d count=%d Y=%.7f left=%.6f right=%.6f rms=%.5f rms16=%.5f peak=%.4f p50=%.4f p90=%.4f%n",
            setting,flags,count,y,2*left/N,2*right/N,rms,rms16,peak,time[FRAMES/2],time[9*FRAMES/10]);
    }
    public static void main(String[] args) {
        if(System.getenv("SPECTRALGI_READ_SAMPLE")==null || FRAMES<32 || FRAMES%16!=0)
            throw new IllegalArgumentException("Use SPECTRALGI_READ_SAMPLE=1 and complete groups of 16 frames");
        NativeBridge.load();
        try {
            for(int scene=0;scene<3;scene++) {
                trial(scene,1|4|32);
                trial(scene,1|4|256);
            }
        } finally {NativeBridge.close();}
    }
}
