package dev.spectralgi;

import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Oblique view of a small sun reflected in a smooth black-bottomed pool.
 * Water in captures can have both windings on the same plane. A paired
 * test catches the missing contribution even if other paths would
 * eventually estimate the same energy with much greater variance. */
public final class WaterImageTest {
    static final int W=36,H=28,N=W*H;
    static final int BLACK=5|(1<<18);
    static final int SAMPLES=96;
    static final float ELEVATION=.43f;
    static final int DIRECT=0,FULL=1,LEFT=2,RIGHT=3,CLOSED=4;

    static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    static void plane(ByteBuffer q,boolean up,float y,int material,float x0,float x1) {
        for(int i=0;i<4;i++) {
            int j=up?i:(4-i)&3;
            q.putFloat(j<2?x0:x1).putFloat(y).putFloat(j==0||j==3?-24f:24f)
                    .putFloat(.5f).putFloat(.5f).putInt(0xffffff);
        }
        q.putInt(material);
    }

    static float[] scene(int screen,int winding) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,bytes(4).putInt(0,-1));
        ByteBuffer q=bytes(500);
        plane(q,true,-.25f,BLACK,-24,24);
        if(screen!=DIRECT) {
            if(winding>=0) plane(q,true,0,3,-24,24);
            if(winding<=0) plane(q,false,0,3,-24,24);
        }
        if(screen>FULL) plane(q,false,3,BLACK,screen==LEFT?0:-24,screen==RIGHT?0:24);
        NativeBridge.offlineSection(0,0,0,q.flip(),q.remaining()/100);
        float h=(float)Math.sqrt(1-ELEVATION*ELEVATION);
        float[] c=new float[32];
        c[1]=2;c[4]=screen==DIRECT?ELEVATION:-ELEVATION;c[5]=h;c[6]=-1;c[10]=h;c[11]=-c[4];
        c[12]=.09f;c[13]=(float)W/H;
        c[15]=ELEVATION;c[16]=h;c[17]=1;c[18]=-1;c[23]=128;c[27]=1;
        return Environment.from(c).naturalWater(true).snapshot();
    }
    static double fresnel() {
        double y=ELEVATION,n=1.3335,c=Math.sqrt(1-(1-y*y)/(n*n));
        double s=(y-n*c)/(y+n*c),p=(n*y-c)/(n*y+c);
        return (s*s+p*p)*.5;
    }

    static double[] render(int force,int screen,int winding,int seed) {
        var camera=scene(screen,winding);
        var film=bytes(16*N);
        var s=OfflineSettings.photo();
        s.strict=true;s.volumes=false;s.dispersion=s.waterDispersion=false;
        s.adaptive=true;s.adaptiveMerging=false;s.adaptiveForce=force;
        s.seed=seed;s.samples=SAMPLES;s.clampRadiance=0;
        NativeBridge.offlineBegin(W,H,s.toNative(0),camera,null,true);
        for(int calls=0;NativeBridge.offlinePasses()<SAMPLES;calls++) {
            if(calls>SAMPLES+128) throw new AssertionError("No progress");
            NativeBridge.offlineRender(1,0,0,W,H);
        }
        NativeBridge.offlineRead(film,null,null,null,null);
        var f=film.asFloatBuffer();
        var result=new double[N];
        for(int i=0;i<N;i++) {
            if(f.get(4*i+3)!=SAMPLES) throw new AssertionError("partial film");
            result[i]=(.2126*f.get(4*i)+.7152*f.get(4*i+1)+.0722*f.get(4*i+2))/SAMPLES;
            if(!Double.isFinite(result[i])) throw new AssertionError("non-finite radiance");
        }
        return result;
    }
    static void compare(int force) {
        double direct=0,full=0,leak=0,split=0,single=0,reverse=0;
        for(int seed:new int[]{5712,15984,20681,115733}) {
            var d=render(force,DIRECT,0,seed);
            var pool=render(force,FULL,0,seed);
            var a=render(force,FULL,1,seed);
            var b=render(force,FULL,-1,seed);
            var l=render(force,LEFT,0,seed);
            var r=render(force,RIGHT,0,seed);
            var black=render(force,CLOSED,0,seed);
            for(int i=0;i<N;i++) {
                direct+=d[i];
                full+=pool[i];
                leak+=Math.abs(black[i]);
                split+=Math.abs(l[i]+r[i]-pool[i]);
                single+=Math.abs(a[i]-pool[i]);
                reverse+=Math.abs(b[i]-pool[i]);
            }
        }
        double ratio=full/(direct*fresnel());
        System.out.printf(Locale.ROOT,
                "Adaptive %d reflected/F %.6f closed %.7g split %.7g single %.7g reverse %.7g%n",
                force,ratio,leak/full,split/full,single/full,reverse/full);
        if(!(Math.abs(ratio-1)<.095 && leak/full<1e-4 && split/full<.005 &&
             single/full<.006 && reverse/full<.006))
            throw new AssertionError("Solar reflection winding, energy or visibility");
    }
    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            compare(3);
            compare(5);
        } finally {
            NativeBridge.offlineClose();
        }
        System.out.println("PASS water image");
    }
}
