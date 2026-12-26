import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.DiffusionProfile;
import java.nio.*;
import java.util.Locale;

/** Two tiles on opposite sides of a straight shadow. The blocker is above the camera.
 *  The only illumination in the shadow comes through the surface chart. */
public final class SubsurfaceTest {
    static final int W=80,H=40,N=W*H;
    static final int SNOW=9|1<<8, ICE=9|4<<8, WAX=9|5<<8, PACK=9|7<<8|123<<16;
    static ByteBuffer bytes(int n) {return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());}
    static void tile(ByteBuffer b,float x0,float x1,float y,float z,float u,int m) {
        for(int k=0;k<4;k++) b.putFloat(k<2?x0:x1).putFloat(y).putFloat(k==0||k==3?-z:z)
                .putFloat(u).putFloat(.5f).putInt(-1);
        b.putInt(m);
    }
    static ByteBuffer atlas(int x,int y,int z) {return bytes(12).putInt(x).putInt(y).putInt(z).flip();}
    record Result(double mean,double edge,double deep,double red,double blue,double lit) {
        double fraction(){return edge/lit;}
    }
    static Result run(int mode,boolean cpu,int left,int right,float amount,boolean mask) throws Exception {
        float[] c=new float[32];
        c[1]=.75f; c[4]=-1;c[6]=1;c[11]=1;c[12]=.625f;c[13]=2;c[18]=2;c[23]=16;c[27]=1;c[29]=1;
        c=Environment.from(c).sun(1,1,0,1,0).subsurface(amount).snapshot();
        ByteBuffer q=bytes(300);
        tile(q,-1,0,0,1,.15f,left);
        tile(q,0,1,0,1,.50f,right);
        // Move the penumbra fully onto the right tile. With the sun disc
        // centred on the seam the left tile was itself partially illuminated.
        tile(q,-3,1.28f,1.25f,2,.83f,0);
        q.flip();
        ByteBuffer albedo=atlas(-1,-1,0xff000000), normal=atlas(0xffff8080,0xffff8080,0xffff8080);
        ByteBuffer spec=atlas(0xffff051a,mask?0xff40051a:0xffff051a,0xff000000);
        int count=mode<0?300:mode==0&&!cpu?640:mode==6?512:mode<2?144:256;
        ByteBuffer b=bytes(N*16);
        if(mode<0) {
            NativeBridge.reset();
            NativeBridge.atlas(3,1,albedo);
            NativeBridge.pbrAtlas(3,1,spec,normal);
            NativeBridge.section(0,0,0,q,3);
            int flags=mode==-2?49|NativeBridge.SPECTRAL_WALK:49;
            for(int i=0;i<count;++i) NativeBridge.render(0,W,H,c,flags,4,0);
            NativeBridge.readLinear(b);
        } else {
            NativeBridge.offlineReset();
            NativeBridge.offlineAtlas(3,1,albedo);
            NativeBridge.offlinePbr(3,1,spec,normal);
            NativeBridge.offlineSection(0,0,0,q,3);
            NativeBridge.offlineHdri(1,1,new float[]{0,0,0});
            float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,97,mode,.012f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(cpu) {
                NativeBridge.offlineCpuSchedule(0,count);
                NativeBridge.offlineCpuStart(6);
                try {
                    long deadline=System.nanoTime()+45_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<count && System.nanoTime()<deadline) Thread.sleep(10);
                    check(NativeBridge.offlineCpuPasses()>=count,"CPU did not finish");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(b,null,null,null);
            } else {
                int step=mode<2?16:1;
                for(int i=0;i<count;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
                NativeBridge.offlineRead(b,null,null,null,null);
            }
        }
        double mean=0,edge=0,deep=0,r=0,bl=0,lit=0;
        for(int i=0;i<N;i++) {
            int x=i%W;
            double k=mode<0?1:b.getFloat(i*16+12);
            double g=b.getFloat(i*16+4)/k;
            check(k>0 && Double.isFinite(g),"pixel "+i);
            mean+=g/N;
            if(x>=W/2-5 && x<W/2-1) {
                edge+=g/(4*H);
                r+=b.getFloat(i*16)/k/(4*H);
                bl+=b.getFloat(i*16+8)/k/(4*H);
            }
            if(x<8)deep+=g/(8*H);
            if(x>=W-12)lit+=g/(12*H);
        }
        var result=new Result(mean,edge,deep,r,bl,lit);
        System.out.printf(Locale.ROOT,"mode=%d cpu=%b left=%d right=%d strength=%.1f mask=%b mean=%.6f edge=%.6f (%.5f) deep=%.6f lit=%.6f R/B=%.4f%n",
                mode,cpu,left>>>8,right>>>8,amount,mask,mean,edge,result.fraction(),deep,lit,r/Math.max(1e-9,bl));
        return result;
    }
    static void check(boolean ok,String msg){if(!ok)throw new AssertionError(msg);}
    static void compare(Result r,Result ref,int m) {
        check(Math.abs(r.mean/ref.mean-1)<(m==6?.2:.055),"total energy mode "+m);
        check(Math.abs(r.fraction()/ref.fraction()-1)<(m==6?.55:.22),"shadow profile mode "+m);
    }
    static void custom(int mode) throws Exception {
        int red=new DiffusionProfile(.125,.0625,.0078125,1,false).material();
        int blue=new DiffusionProfile(.0078125,.0625,.125,1,false).material();
        int painted=new DiffusionProfile(.125,.0625,.0078125,1,true).material();
        int local=new DiffusionProfile(.125,.0625,.0078125,0,false).material();
        Result warm=run(mode,false,red,red,1,true),cool=run(mode,false,blue,blue,1,false);
        Result seam=run(mode,false,red,blue,1,false);
        Result mask=run(mode,false,painted,painted,1,true);
        Result clear=run(mode,false,painted,painted,1,false);
        Result zero=run(mode,false,local,local,1,false);
        check(warm.fraction()>.01 && cool.fraction()>.01,"missing custom diffusion");
        check(warm.red*cool.blue>2*cool.red*warm.blue,"custom wavelength dependence");
        check(seam.fraction()<.001 && mask.fraction()<.001 && zero.fraction()<.001,
                "custom profile seam, mask or local weight");
        compare(clear,warm,mode);
        if(mode==0) {
            compare(run(mode,true,red,red,1,true),warm,0);
            compare(run(1,false,red,red,1,true),warm,1);
        }
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            for(int m:new int[]{0,-1}) {
                Result off=run(m,false,SNOW,SNOW,0,false), snow=run(m,false,SNOW,SNOW,1,false);
                Result seam=run(m,false,SNOW,ICE,1,false);
                Result ice=run(m,false,ICE,ICE,1,false);
                Result wax=run(m,false,WAX,WAX,1,false);
                Result pack=run(m,false,PACK,PACK,1,false),masked=run(m,false,PACK,PACK,1,true);
                check(snow.fraction()>.01 && ice.fraction()>snow.fraction(),"diffusion length");
                check(off.fraction()<.001 && seam.fraction()<.001,"disconnected patches");
                check(pack.fraction()>.01 && masked.fraction()<.001,"authored SSS mask");
                check(snow.deep<snow.edge*.06,"profile tail");
                check(ice.blue/ice.red>wax.blue/wax.red*1.35,"wavelength dependence");
                if(m==0) compare(run(0,true,SNOW,SNOW,1,false),snow,0);
                if(m==0 && Boolean.getBoolean("all")) for(int k=1;k<8;k++)
                    compare(run(k,false,SNOW,SNOW,1,false),snow,k);
            }
            for(int mode : new int[]{0,-1,-2}) custom(mode);
            System.out.println("PASS spatial diffusion, seams, custom spectra and pack masks");
        } finally {NativeBridge.offlineClose(); NativeBridge.close();}
    }
}
