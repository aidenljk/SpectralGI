package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Integrate the actual triangles in atlas space. A rectangular UV
 * average would miss unequal triangle areas at a bent seam. */
public final class TorchFlameTest {
    private static final ByteOrder ORDER = ByteOrder.nativeOrder();
    private static final ByteBuffer src = ByteBuffer.allocate(100).order(ORDER);
    private static final ByteBuffer dst = ByteBuffer.allocate(100*TorchFlame.HEAD_QUADS).order(ORDER);
    private static final ByteBuffer prev = ByteBuffer.allocate(dst.capacity()).order(ORDER);
    static double worst, imbalance, minimum = 1;
    static int count;

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    static double area(int i, int j, int k) {
        double ax = dst.getFloat(j)-dst.getFloat(i);
        double ay = dst.getFloat(j+4)-dst.getFloat(i+4);
        double az = dst.getFloat(j+8)-dst.getFloat(i+8);
        double bx = dst.getFloat(k)-dst.getFloat(i);
        double by = dst.getFloat(k+4)-dst.getFloat(i+4);
        double bz = dst.getFloat(k+8)-dst.getFloat(i+8);
        double x=ay*bz-az*by, y=az*bx-ax*bz, z=ax*by-ay*bx;
        return .5*Math.sqrt(x*x+y*y+z*z);
    }
    static void checkFootprint(int code, int size, int left, int top) {
        double[] power = new double[4];
        for (int i=0; i<dst.capacity(); i+=100) {
            double p=area(i,i+24,i+48), q=area(i,i+48,i+72);
            minimum = Math.min(minimum, Math.min(p,q));
            int scale = (dst.getInt(i+96)>>8)&255;
            check(scale>0 && (dst.getInt(i+96)&~0xff00)==0x90005,"material");
            int row = i<400 ? 1 : 0;
            for (int j=i; j<i+96; j+=24) {
                float u=dst.getFloat(j+12)*size-left;
                float v=dst.getFloat(j+16)*size-top;
                check(u>0 && u<2 && v>row && v<row+1, "palette");
                check(dst.getInt(j+20)==-1, "tint");
            }
            double u0=dst.getFloat(i+12)*size-left;
            double u1=dst.getFloat(i+36)*size-left;
            double s=(1-u0)/(u1-u0);
            check(0<s && s<1, "missing texel");
            double a=p*s*s+q*(2*s-s*s);
            double b=p+q-a;
            int first = row*2+(u1<u0 ? 1 : 0);
            power[first]+=scale*a;
            power[first^1]+=scale*b;
        }
        for (int i=0; i<4; i++) {
            double target=5.0/256*code;
            worst = Math.max(worst, Math.abs(power[i]/target-1));
            imbalance = Math.max(imbalance, Math.abs(power[i]-power[i^1])/target);
        }
        count++;
    }
    static double[] point(ByteBuffer b, int at) {
        return new double[]{b.getFloat(at),b.getFloat(at+4),b.getFloat(at+8)};
    }
    static double[] axis(double[] a, double[] b) {
        double x=b[0]-a[0], y=b[1]-a[1], z=b[2]-a[2];
        double l=Math.sqrt(x*x+y*y+z*z);
        return new double[]{x/l,y/l,z/l};
    }
    static double distance(double[] a, double[] b, double[] v) {
        return ((b[0]-a[0])*v[0]+(b[1]-a[1])*v[1]+(b[2]-a[2])*v[2])*16;
    }
    // LEQUAL composites against the game's original mesh. Its bright
    // corner must not protrude, including on a tilted wall mount.
    static void checkDepth(int shift) {
        double[][] p=new double[4][];
        for (int i=0;i<4;i++) p[i]=point(src,24*((i-shift)&3));
        double[] a=axis(p[0],p[1]), b=axis(p[0],p[3]);
        double[] n={a[1]*b[2]-a[2]*b[1],a[2]*b[0]-a[0]*b[2],a[0]*b[1]-a[1]*b[0]};
        for (int ring=0;ring<2;ring++) {
            for (int i=0;i<4;i++) {
                double[] v=point(dst,400*ring+100*i+72);
                int u=i==1||i==2 ? 1 : -1;
                int t=i>=2 ? 1 : -1;
                check(distance(p[i],v,a)*u>.02 && distance(p[i],v,b)*t>.02, "exposed side");
                check(distance(p[i],v,n)*(ring==0 ? -1 : 1)>.02, "exposed cap");
            }
        }
    }
    static void run(int code, int size, int offset, double angle, int axis, int shift) {
        int left=size-19, top=size-58;
        src.clear();
        for (int k=0; k<4; k++) {
            int i=(k+shift)&3;
            int u=i>=2 ? 2 : 0;
            int v=i==1 || i==2 ? 2 : 0;
            double x=(1-u)*Math.cos(angle)/16, y=(1-u)*Math.sin(angle)/16, z=(1-v)/16.;
            for(double d : new double[]{axis==0?x:-z,y,axis==0?z:x}) {
                src.putFloat((float)(Math.round((d+offset+.3921)*32768)/32768.));
            }
            src.putFloat((float)(left+u)/size).putFloat((float)(top+v)/size).putInt(-1);
        }
        src.putInt(0x90005 | (code<<8)).flip();
        TorchFlame.head(src,0,dst.clear());
        check(dst.position()==dst.capacity() && src.position()==0,"layout");
        dst.flip();
        if (shift==0) prev.clear().put(dst.duplicate()).flip();
        else check(prev.equals(dst),"orientation");
        checkDepth(shift);
        checkFootprint(code,size,left,top);
    }
    public static void main(String[] args) {
        for (int code : new int[]{80,128})
            for (int size=512; size<=16384; size*=2)
                for (int offset : new int[]{0,7,15})
                    for (double angle : new double[]{0, Math.PI/8, -Math.PI/8})
                        for (int axis=0; axis<2; axis++)
                            for (int shift=0; shift<4; shift++) run(code,size,offset,angle,axis,shift);
        System.out.printf(Locale.ROOT, "%d caps. Max power error %.8g, pair difference %.8g, min area %.8g%n",
                count,worst,imbalance,minimum);
        check(worst<.002 && imbalance<.002 && minimum>1.e-6, "stock spectrum budget");
        System.out.println("PASS torch spectral power and orientation");
    }
}
