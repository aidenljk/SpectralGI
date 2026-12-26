import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Exercise a frequency above the Nyquist limit of both spherical maps.
 * Fit the angular pattern in linear radiance, with no image files or DLSS. */
public final class SkyPatchTest {
    static final int W=192,H=120,N=W*H;
    static final GraphicsProgram FRINGES=GraphicsProgram.compile("""
            spectralgi 1
            sky = .48 + .32 * sin(2950 * dir.z)
            key = 0
            """);
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean v,String why) { if(!v) throw new AssertionError(why); }
    static float[] camera(float pan,float slope) {
        float[] c=new float[32];
        c[1]=80;
        c[3]=(float)Math.cos(pan); c[5]=(float)Math.sin(pan);
        c[6]=-c[5]; c[8]=c[3]; c[10]=1;
        c[12]=slope; c[13]=(float)W/H; c[23]=512; c[27]=1;
        return Environment.from(c).sun(0,1,0,1,0).sky(true,2.2f)
                .clouds(false,0,192,62,1).night(0,0).snapshot();
    }
    enum Mode { LIVE, REFERENCE, GPU, CPU }
    static double[] film(Mode mode,float[] c) throws Exception {
        int count=16;
        ByteBuffer b=bytes(16*N);
        boolean live=mode==Mode.LIVE || mode==Mode.REFERENCE;
        if(live) {
            for(int i=0;i<8;i++) NativeBridge.render(0,W,H,c,mode==Mode.LIVE?1:33,4,0);
            NativeBridge.readLinear(b);
        } else {
            float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,0,.025f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(mode==Mode.GPU) {
                NativeBridge.offlineRender(count,0,0,W,H);
                NativeBridge.offlineRead(b,null,null,null,null);
            } else {
                NativeBridge.offlineCpuSchedule(0,count);
                NativeBridge.offlineCpuStart(6);
                try {
                    long deadline=System.nanoTime()+60_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<count && System.nanoTime()<deadline) Thread.sleep(10);
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(b,null,null,null);
            }
        }
        double[] g=new double[N];
        for(int i=0;i<N;i++) {
            double n=live?1:b.getFloat(i*16+12);
            g[i]=b.getFloat(i*16+4)/n;
            check(Double.isFinite(g[i]) && (live || n==count),"film");
        }
        return g;
    }
    static void compare(Mode mode,float pan,float slope) throws Exception {
        var c=FRINGES.apply(camera(pan,slope));
        var g=film(mode,c);
        double xx=0,xy=0,yy=0,x=0,y=0;
        for(int i=0;i<N;i++) {
            double u=(2*(i%W+.5)-W)*slope/H,v=(2*(i/W+.5)-H)*slope/H;
            double z=(c[5]+c[8]*u)/Math.sqrt(1+u*u+v*v);
            double a=Math.sin(2950*z),b=g[i];
            xx+=a*a; xy+=a*b; yy+=b*b; x+=a; y+=b;
        }
        xx-=x*x/N; xy-=x*y/N; yy-=y*y/N;
        double corr=xy/Math.sqrt(xx*yy),contrast=(xy/xx)/(y/N);
        System.out.printf(Locale.ROOT,"%s pan %.3f slope %.4f correlation %.5f contrast %.5f%n",
                mode,pan,slope,corr,contrast);
        check(corr>.92 && contrast>.48 && contrast<.76,"aliasing or stale projection");
    }
    static void cloud() throws Exception {
        float[] c=camera(0,.022f);
        float s=(float)Math.sin(.81),t=(float)Math.cos(.81);
        c[0]=988.5f; c[2]=835.5f; c[3]=-t; c[4]=s; c[8]=-1; c[9]=s; c[10]=t;
        c=Environment.from(c).sun(-t,s,0,1,0).clouds(true,.62f,192,62,1).cloudRadius(10)
                .wind(.42f,5).cloudTravel(233).weather(.12f,0,0,.12f)
                .rainbows(true).precipitation(false,1).snapshot();
        var a=film(Mode.GPU,c);
        var b=film(Mode.CPU,c);
        double x=0,y=0,diff=0;
        for(int i=0;i<N;i++) {
            // Avoid the disc. Its subpixel boundary noise is many times
            // brighter than the atmospheric and cloud signal.
            if(Math.hypot(i%W+.5-W*.5,i/W+.5-H*.5)<21) continue;
            x+=a[i]; y+=b[i]; diff+=Math.abs(a[i]-b[i]);
        }
        System.out.printf(Locale.ROOT,"cloud CPU / GPU %.6f, pixel L1 / energy %.6f%n",y/x,diff/x);
        check(x>1 && Math.abs(y/x-1)<.035 && diff/x<.3,"spectral cloud patch");
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            NativeBridge.reset(); NativeBridge.offlineReset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
            NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,-1));
            compare(Mode.LIVE,0,.017f);
            compare(Mode.LIVE,.215f,.017f);
            compare(Mode.LIVE,.215f,.009f);
            film(Mode.LIVE,FRINGES.apply(camera(0,.7f)));
            compare(Mode.LIVE,0,.017f);
            compare(Mode.REFERENCE,0,.017f);
            compare(Mode.GPU,0,.017f);
            compare(Mode.CPU,-.24f,.017f);
            cloud();
            System.out.println("PASS perspective sky, pan and zoom, CPU cloud transport");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
