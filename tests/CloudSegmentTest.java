import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.*;
import java.util.*;

/** Finite optics test. A dark plate can end before, inside, or beyond the same
 * cloud. With a black dome and no key, the only light is the intercepted layer. */
public final class CloudSegmentTest {
    static final int W=52,H=38,N=W*H;
    static final GraphicsProgram DARK=GraphicsProgram.compile("spectralgi 1\nsky=0\nkey=0");
    static ByteBuffer bytes(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }
    static ByteBuffer plate(int y) {
        ByteBuffer b=bytes(100);
        for(int i=0;i<4;i++) b.putFloat(i<2?-512:512).putFloat(y).putFloat(i==0||i==3?-512:512)
            .putFloat(.5f).putFloat(.5f).putInt(-1);
        return b.putInt(0).flip();
    }
    static float[] camera(float x,float travel) {
        float[] c=new float[32];
        c[0]=x; c[1]=289; c[4]=-1; c[6]=1; c[11]=1;
        c[12]=.79f; c[13]=(float)W/H; c[18]=12; c[23]=400; c[27]=1;
        return DARK.apply(Environment.from(c).sun(.25f,1,.3f,1,0).sky(true,2.4f)
            .clouds(true,.83f,160,74,.45f).cloudRadius(10).wind(0,4).cloudTravel(travel).snapshot());
    }
    static double[] render(int mode,int y,float x,float drift,boolean cpu) throws Exception {
        return render(mode,y,x,drift,cpu,-1);
    }
    static double[] render(int mode,int y,float x,float drift,boolean cpu,float growthTime) throws Exception {
        return render(mode,y,x,drift,cpu,growthTime,-1);
    }
    static double[] render(int mode,int y,float x,float drift,boolean cpu,float growthTime,float ice) throws Exception {
        float[] c=camera(x,drift);
        if(ice>=0) c=Environment.from(c).cloudIce(ice).snapshot();
        if(growthTime>=0) {
            c=Environment.from(c).convection(true).snapshot();
            c[18]=growthTime;
        }
        // The first 20 Adaptive iterations measure techniques and train the guides.
        int count=mode==6?96:mode==7?64:mode<0?16:8;
        ByteBuffer b=bytes(N*16);
        if(mode<0) {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,0xff000000));
            if(y!=0)NativeBridge.section(0,0,0,plate(y),1);
            for(int i=0;i<count;++i) NativeBridge.render(0,W,H,c,33,4,0);
            NativeBridge.readLinear(b);
        } else {
            NativeBridge.offlineSection(0,0,0,plate(y),y==0?0:1);
            float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,mode,.025f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(cpu) {
                NativeBridge.offlineCpuSchedule(0,count);
                NativeBridge.offlineCpuStart(6);
                try {
                    long deadline=System.nanoTime()+40_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<count && System.nanoTime()<deadline) Thread.sleep(10);
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(b,null,null,null);
            } else {
                if(mode<2) NativeBridge.offlineRender(count,0,0,W,H);
                else for(int i=0;i<count;i++) NativeBridge.offlineRender(1,0,0,W,H);
                NativeBridge.offlineRead(b,null,null,null,null);
            }
        }
        double[] r=new double[N];
        for(int i=0;i<N;i++) {
            double k=mode<0?1:b.getFloat(i*16+12);
            r[i]=b.getFloat(i*16+4)/k;
            if(!(k>0 && Double.isFinite(r[i]))) throw new AssertionError("Pixel "+i);
        }
        System.out.printf(Locale.ROOT,"mode=%d y=%d CPU=%b x=%.0f travel=%.0f mean=%.8f%n",mode,y,cpu,x,drift,mean(r));
        return r;
    }
    static double mean(double[] v) {return Arrays.stream(v).average().orElseThrow();}
    static double delta(double[] a,double[] b) {
        double error=0;
        for(int i=0;i<N;i++)error+=Math.abs(a[i]-b[i]);
        return error/(N*mean(a));
    }
    static void check(boolean x,String why) { if(!x)throw new AssertionError(why); }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,0xff000000));
            for(int m:new int[]{-1,0}) {
                double[] full=render(m,64,0,0,false),front=render(m,251,0,0,false),part=render(m,200,0,0,false);
                check(mean(front)<.00001,"foreground leak");
                check(mean(full)>.01 && mean(part)>.00001 && mean(part)<mean(full)*.99,"finite interval");
                double[] moving=render(m,64,0,57,false),same=render(m,64,57,57,false);
                System.out.printf(Locale.ROOT,"wind %.7f co-moving %.7f%n",delta(full,moving),delta(full,same));
                check(delta(full,moving)>.035 && delta(full,same)<.03,"drift");
                double[] growth=render(m,64,0,0,false,237);
                double[] wrap=render(m,64,0,0,false,86400);
                System.out.printf(Locale.ROOT,"growth %.7f wrap %.7f%n",delta(full,growth),delta(full,wrap));
                check(delta(full,growth)>.035 && delta(full,wrap)<.03,"evolving density");
                var frozen=render(m,64,0,0,false,-1,.75f);
                double change=delta(frozen,full);
                System.out.printf(Locale.ROOT,"ice phase change %.7f%n",change);
                check(change>.0001 && Double.isFinite(change),"ice phase had no effect");
                check(delta(full,render(m,64,0,0,false))<.03,"stale profile after ice");
                if(m<0)continue;
                var cpuIce=render(m,64,0,0,true,-1,.75f);
                System.out.printf(Locale.ROOT,"ice GPU/CPU delta %.7f%n",delta(frozen,cpuIce));
                check(delta(frozen,cpuIce)<.05,"ice CPU path");
                check(delta(growth,render(m,64,0,0,true,237))<.05,"evolving density CPU");
                double[] ref=render(m,64,0,0,true);
                System.out.printf(Locale.ROOT,"GPU/CPU delta %.7f%n",delta(full,ref));
                check(delta(full,ref)<.05,"CPU path");
                if(Boolean.getBoolean("all"))for(int mode:new int[]{1,2,3,4,5,6,7}) {
                    double[] other=render(mode,64,0,0,false);
                    check(Math.abs(mean(other)/mean(full)-1)<(mode==6?.15:.03),"integrator "+mode);
                }
                check(mean(render(0,0,0,0,false))<.00001,"sky double counting");
            }
            System.out.println("PASS finite cloud segments");
        } finally {NativeBridge.offlineClose(); NativeBridge.close();}
    }
}
