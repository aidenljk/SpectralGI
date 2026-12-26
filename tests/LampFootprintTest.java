import dev.spectralgi.BlockMaterial;
import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Move a half-pixel light through 64 pixel phases. Compare integrated
 * camera radiance and centroid against the projected polygon. A black
 * screen, a solid blocker and a partly occluded profile test visibility. */
public final class LampFootprintTest {
    private static final boolean OUTPUT=Boolean.getBoolean("lampOutput");
    private static final int W=OUTPUT?640:64,H=OUTPUT?480:48,STEPS=64,GLOW=5|(1<<18);
    private static final int FLAGS=Integer.getInteger("flags",OUTPUT?9:1);
    private static final boolean REPORT=Boolean.getBoolean("reportOnly");
    private static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    private static final ByteBuffer pixels=bytes(16*W*H);

    private static void face(ByteBuffer q,float x0,float x1,float radius,float z,int m) {
        for(int i=0;i<4;++i) {
            boolean up=i==1 || i==2;
            q.putFloat(i<2?x0:x1).putFloat(up?radius:-radius).putFloat(z)
                    .putFloat(i<2?0:1).putFloat(up?1:0).putInt(0xffffff);
        }
        q.putInt(m);
    }

    // Exact image-space area and centroid of the two projected triangles.
    // For the folded case the same object-space area can be seen at
    // different angles as the eye traverses the footprint.
    private record Projection(double flux,double x,double y) {}
    private static Projection projected(ByteBuffer q,float cx,float cy) {
        double[] x=new double[4],y=new double[4];
        for(int i=0;i<4;i++) {
            int p=100+24*i;
            double scale=H/q.getFloat(p+8);
            x[i]=(cx-q.getFloat(p))*scale;
            y[i]=(q.getFloat(p+4)-cy)*scale;
        }
        double a=0,mx=0,my=0;
        for(int i=1;i<=2;i++) {
            double w=Math.abs((x[i]-x[0])*(y[i+1]-y[0])-(x[i+1]-x[0])*(y[i]-y[0]))/2;
            a+=w;
            mx+=w*(x[0]+x[i]+x[i+1])/3;
            my+=w*(y[0]+y[i]+y[i+1])/3;
        }
        return new Projection(a*32,mx/a,my/a);
    }

    private static void run(boolean mask,int blocker,int shape) {
        NativeBridge.reset();
        NativeBridge.tiers(0,3,16,128);
        var atlas=bytes(16*16*4);
        for(int j=0;j<16;++j) for(int i=0;i<16;++i)
            atlas.putInt(i>=7 && i<9 && j>=7 && j<9?-1:0);
        NativeBridge.atlas(16,16,atlas.flip());
        var q=bytes(300);
        face(q,-96,96,96,49,GLOW);
        float unit=48f/H, a=(mask?2:.25f)*unit;
        int lamp=mask?BlockMaterial.vanilla("torch",true):GLOW|(32<<19);
        face(q,-a,a,a,48,lamp);
        if(shape>0) {
            q.putFloat(124,-.5f*a);
            q.putFloat(148,.5f*a);
            if(shape==2) q.putFloat(156,48+1.6f*a);
        }
        if(blocker>0) face(q,-4,blocker==2?4:0,4,24,GLOW);
        NativeBridge.section(0,0,0,q.flip(),blocker>0?3:2);
        float[] c=new float[32];
        c[5]=1; c[6]=-1; c[10]=1; c[12]=.5f; c[13]=(float)W/H;
        c[15]=c[18]=-1; c[23]=96; c[27]=c[29]=1;
        int[] size={W,H};
        if(OUTPUT) {
            c=GraphicsProgram.compile("spectralgi 1\nkey = 0\nsky = 0\n")
                    .apply(Environment.from(c).sky(true,2.2f).snapshot());
            size=NativeBridge.dlss(W,H,3);
            if(size==null) throw new AssertionError(NativeBridge.dlssStatus());
        }
        double sum=0,sq=0,lo=Double.POSITIVE_INFINITY,hi=0,error=0,position=0;
        for(int i=0;i<STEPS;++i) {
            // At Z=48, one pixel spans 48/H blocks. Each axis samples
            // eight different subpixel positions off the texel borders.
            float dx=((i&7)+.5f)/8-.5f,dy=((i>>3)+.5f)/8-.5f;
            c[0]=unit*dx; c[1]=unit*dy;
            NativeBridge.render(0,size[0],size[1],c,FLAGS,3,0);
            if(NativeBridge.lightCount()<1) throw new AssertionError("lamp outside the light grid");
            if(OUTPUT) {
                if(!NativeBridge.dlssActive()) throw new AssertionError(NativeBridge.dlssStatus());
                NativeBridge.readReconstructed(pixels,W,H);
            } else NativeBridge.readLinear(pixels);
            double energy=0,x=0,y=0;
            for(int k=0;k<W*H;k++) {
                // Reconstructed black has a small nonzero floor on NGX.
                // The projected light and all its taps fit this aperture.
                if(OUTPUT && (Math.abs(k%W-W/2+.5)>4 || Math.abs(k/W-H/2+.5)>4)) continue;
                double v=pixels.getFloat((OUTPUT?12:16)*k+4);
                energy+=v;
                x+=v*(k%W+.5-W*.5);
                y+=v*(k/W+.5-H*.5);
            }
            Projection ref=shape==0?new Projection(8,dx,-dy):projected(q,c[0],c[1]);
            if(blocker==0 && energy>0)
                position=Math.max(position,Math.hypot(x/energy-ref.x,y/energy-ref.y));
            double truth=ref.flux*(blocker==0?1:blocker==2?0:Math.clamp(.5+2*dx,0,1));
            error+=Math.abs(energy-truth);
            sum+=energy; sq+=energy*energy; lo=Math.min(lo,energy); hi=Math.max(hi,energy);
        }
        double mean=sum/STEPS,sd=Math.sqrt(Math.max(0,sq/STEPS-mean*mean));
        System.out.printf(Locale.ROOT,"sprite %b blocker %d mean %.7g sd %.7g range %.6g..%.6g MAE %.6g maxPixel %.6g shape %d%n",
                          mask,blocker,mean,sd,lo,hi,error/STEPS,position,shape);
        if(!REPORT && !(error/STEPS<(blocker==1?.06:.015) && position<.015 && (blocker!=2 || hi<(OUTPUT?1e-3:1e-6))))
            throw new AssertionError("lamp footprint or occlusion");
    }

    private static void bounds() {
        // At a corner of the traced box a lamp can be farther than
        // one radius in Euclidean distance. The table is shared by
        // all cameras in an eight-block cell, in either travel order.
        for(boolean reverse:new boolean[]{false,true}) {
            NativeBridge.reset();
            NativeBridge.tiers(0,3,16,48);
            NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
            var q=bytes(300);
            face(q,54,55,.25f,54,GLOW|(32<<19));
            face(q,-48,-47,.25f,0,GLOW|(32<<19));
            face(q,57,58,.25f,0,GLOW|(32<<19));
            NativeBridge.section(0,0,0,q.flip(),3);
            float[] c=new float[32];
            c[5]=1; c[6]=-1; c[10]=1; c[12]=.5f; c[13]=(float)W/H;
            c[15]=c[18]=-1; c[23]=48; c[27]=1;
            long revision=-1;
            for(int i=0;i<2;i++) {
                c[0]=c[2]=(i==0)==reverse?7.9f:.1f;
                NativeBridge.render(0,W,H,c,FLAGS,3,0);
                if(NativeBridge.lightCount()!=2 || (i>0 && NativeBridge.lightRevision()!=revision))
                    throw new AssertionError("camera-dependent contents inside a cached cell");
                revision=NativeBridge.lightRevision();
            }
        }
    }

    public static void main(String[] args) {
        if(!OUTPUT && !"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE"))) throw new IllegalArgumentException("need raw RGB samples");
        NativeBridge.load();
        try {
            for(boolean mask:new boolean[]{false,true}) for(int i=0;i<3;++i) run(mask,i,0);
            for(int shape=1;shape<=2;shape++) {
                run(false,0,shape);
                run(false,2,shape);
            }
            if(!REPORT) {
                if(!OUTPUT) bounds();
                System.out.println("PASS subpixel lamps, flux, centre and visibility in "+(OUTPUT?"DLSS output":"raw samples"));
            }
        } finally { NativeBridge.close(); }
    }
}
