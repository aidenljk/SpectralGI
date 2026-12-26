import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Sunlight transmitted through a planar face to a receiver embedded
 * in glass or ice. Connect from the receiver and independently splat
 * forward photons from above the world. Test all illuminated axes. */
public final class SolidSunTest {
    static final int W=80,H=48;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void plate(ByteBuffer b,int axis,float sign,float depth,int kind) {
        float[] pos=new float[3];
        for(int i=0;i<4;i++) {
            pos[axis]=8-sign*depth;
            pos[(axis+1)%3]=8+(i==1 || i==2?7:-7);
            pos[(axis+2)%3]=8+(i>=2?7:-7)*sign;
            b.putFloat(pos[0]).putFloat(pos[1]).putFloat(pos[2]);
            b.putFloat(kind==0?.75f:.25f).putFloat(.5f).putInt(-1);
        }
        b.putInt(kind);
    }

    static double[] measure(int material,int axis,float sign,float cosine,boolean photons) {
        NativeBridge.reset();
        ByteBuffer quads=buffer(200);
        plate(quads,axis,sign,0,material);
        plate(quads,axis,sign,1.25f,0);
        NativeBridge.section(0,0,0,quads.flip(),2);
        float[] c=new float[24];
        c[0]=c[1]=c[2]=8;
        c[axis]+=sign*1.8f;
        c[3+axis]=-sign;
        c[6+(axis+1)%3]=1;
        c[9+(axis+2)%3]=sign;
        c[12]=.23f; c[13]=(float)W/H;
        c[14+axis]=sign*cosine;
        c[axis==1?14:15]=(float)Math.sqrt(1-cosine*cosine);
        c[17]=1; c[18]=-1; c[23]=100;
        // Dispersive camera paths exceed the starting queue budget.
        // Warm that budget and discard its history before measurement.
        ByteBuffer film=buffer(16*W*H);
        for(int i=0;i<4;i++) NativeBridge.render(0,W,H,c,4,4,0);
        for(int i=0;i<64;i++) NativeBridge.render(0,W,H,c,photons?22:20,4,photons?480:0);
        NativeBridge.readLinear(film);
        double[] result=new double[3];
        for(int i=0;i<W*H;i++) for(int j=0;j<3;j++)
            result[j]+=film.getFloat(i*16+j*4)/(W*H);
        return result;
    }

    public static void main(String[] args) {
        NativeBridge.load();
        Locale.setDefault(Locale.ROOT);
        try {
            NativeBridge.atlas(2,1,buffer(8).putInt(0x00ffffff).putInt(0xffbbbbbb).flip());
            double maximum=0;
            for(int m:new int[]{1,6}) for(int d:new int[]{1,-1,2,3,-3}) {
                int axis=Math.abs(d)-1;
                float sign=Math.signum(d),cosine=d==2?.75f:d<0?.27f:.81f;
                double[] eye=measure(m,axis,sign,cosine,false),light=measure(m,axis,sign,cosine,true);
                System.out.printf("material %d face %2d cos %.2f eye %.6f photons %.6f ratio %.5f %.5f %.5f%n",
                        m,d,cosine,eye[1],light[1],eye[0]/light[0],eye[1]/light[1],eye[2]/light[2]);
                for(int j=0;j<3;j++) {
                    if(!(eye[j]>.005 && light[j]>.005)) throw new AssertionError("unlit");
                    maximum=Math.max(maximum,Math.abs(eye[j]/light[j]-1));
                }
            }
            System.out.printf("worst energy difference %.6f%n",maximum);
            if(!(maximum<.035)) throw new AssertionError("directional energy");
            System.out.println("PASS embedded sun and photon reciprocity");
        } finally { NativeBridge.close(); }
    }
}
