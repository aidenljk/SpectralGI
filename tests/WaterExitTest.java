import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Compare direct solar radiance through a top, a side, and a transparent
 * cover sharing the water boundary. A 45-degree sun is invariant under
 * a swap of X and Y. A short roof blocks the wrong top-only solution. */
public final class WaterExitTest {
    private static final int W=96, H=64, N=W*H, FLAGS=1|16; // GI, solar component only
    private static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    private static void face(ByteBuffer q,boolean side,float height,int material,int contact,float stop) {
        for(int j=0;j<4;j++) {
            float a=j<2?-40:stop, b=(j==1 || j==2)?40:-40;
            int rgba=material==0?0xffeeeeee:contact==0?-1:0xffffff|((contact>>>(8*j))<<24);
            q.putFloat(side?height:a).putFloat(side?a:height).putFloat(side?-b:b);
            q.putFloat(.5f).putFloat(.5f).putInt(rgba);
        }
        q.putInt(material);
    }
    private static double measure(int azimuth,boolean roof,int cover) throws Exception {
        boolean side=azimuth>=0;
        int x=side?new int[]{1,0,-1,0}[azimuth]:1;
        int z=side?new int[]{0,1,0,-1}[azimuth]:0;
        NativeBridge.reset();
        NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
        var q=bytes(400);
        face(q,side,0,0,0,40);
        face(q,side,2,3,cover,40);
        if(cover!=0) face(q,side,2.25f,cover,0,40);
        if(roof) face(q,false,1.7f,0,0,2.3f);
        // Rotate the chart, camera and sun together about the vertical.
        // The material contact is encoded in the four vertex alphas.
        q.flip();
        for(int base=0;base<q.limit();base+=100) for(int v=base;v<base+96;v+=24) {
            float a=q.getFloat(v), b=q.getFloat(v+8);
            q.putFloat(v,a*x-b*z);
            q.putFloat(v+8,a*z+b*x);
        }
        NativeBridge.section(0,0,0,q,q.remaining()/100);
        float[] c=new float[32];
        c[side?0:1]=.12f; c[side?3:4]=-1; c[side?7:6]=1; c[11]=side?1:-1;
        c[12]=.04f; c[13]=(float)W/H; c[15]=1; c[18]=-1; c[23]=192; c[27]=1;
        for(int v=0;v<12;v+=3) {
            float a=c[v], b=c[v+2];
            c[v]=a*x-b*z;
            c[v+2]=a*z+b*x;
        }
        c=Environment.from(c).sun(.70710677f*x,.70710677f,.70710677f*z,1,0).sky(true,2.2f)
                .naturalWater(true).night(0,0).aerialPerspective(false).snapshot();
        long start=System.nanoTime();
        while(!NativeBridge.prepareLive(FLAGS,GraphicsProgram.EMPTY,true)) {
            if(System.nanoTime()-start>300_000_000_000L) throw new AssertionError("Live pipeline timeout");
            Thread.sleep(8);
        }
        ByteBuffer raw=bytes(16*N);
        var f=raw.asFloatBuffer();
        double total=0;
        final int frames=128;
        for(int i=-8;i<frames;i++) {
            NativeBridge.renderAt(0,W,H,c,FLAGS,1,0,3);
            if(i<0) continue;
            NativeBridge.readLinear(raw.clear());
            for(int j=0;j<N;j++) total+=.2126*f.get(j*4)+.7152*f.get(j*4+1)+.0722*f.get(j*4+2);
        }
        double mean=total/(N*frames);
        System.out.printf(Locale.ROOT,"quarterTurns=%d roof=%s cover=%d Y=%.8g%n",azimuth,roof,cover,mean);
        return mean;
    }

    public static void main(String[] args) throws Exception {
        if(!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE"))) throw new AssertionError("raw walk required");
        NativeBridge.load();
        try {
            for(int cover:new int[]{0,1,6}) {
                double top=measure(-1,false,cover);
                if(!(top>.1)) throw new AssertionError("missing overhead source for cover "+cover);
                for(int quarter=0;quarter<4;quarter++) {
                    double side=measure(quarter,false,cover);
                    double ledge=measure(quarter,true,cover);
                    if(!(Math.abs(side/top-1)<.035) || !(Math.abs(ledge/top-1)<.035))
                        throw new AssertionError("cover "+cover+" turn "+quarter+" top "+top+" side "+side+" roof "+ledge);
                }
            }
            System.out.println("PASS submerged solar exits through all four walls");
        } finally { NativeBridge.close(); }
    }
}
