package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import dev.spectralgi.api.Environment;

/** A white lower hemisphere beyond a truncated ocean. No scattering
 * or return from the black upper hemisphere in the absorption control.
 * Adding a parallel pane must not shorten the path to the horizon. */
public final class OpenWaterTest {
    private static final int W=128,H=64;
    private static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    private static final ByteBuffer pixels=bytes(W*H*16);

    private static void face(ByteBuffer b,float y,int material,boolean top) {
        for(int v=0;v<4;++v) {
            int i=top?v:3-v;
            b.putFloat(i<2?-32:32).putFloat(y).putFloat(i==1||i==2?32:-32).putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        b.putInt(material);
    }

    private static double[] signal(String path,int flags,boolean natural) {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
        var hdri=new float[8*4*3];
        Arrays.fill(hdri,4*4*3,hdri.length,1);
        NativeBridge.realtimeHdri(8,4,hdri);
        ByteBuffer b=bytes(400);
        face(b,4,0,false);
        if(path.equals("pane")) {
            face(b,1.25f,1,true);
            face(b,1,1,false);
        }
        if(path.equals("water")||path.equals("pane")) face(b,0,3,true);
        NativeBridge.section(0,0,0,b.flip(),b.limit()/100);
        float[] c=new float[32];
        c[1]=2; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.02f; c[13]=(float)W/H; c[15]=c[18]=-1; c[17]=c[27]=c[29]=1;
        c[19]=path.equals("dive")?1:0; c[23]=96;
        c=Environment.from(c).naturalWater(natural).snapshot();
        for(int i=0;i<12;++i) NativeBridge.render(0,W,H,c,flags,4,0);
        NativeBridge.readLinear(pixels.clear());
        double[] out=new double[3];
        for(int j=0;j<W*H;++j)
            for(int i=0;i<3;++i) out[i]+=pixels.getFloat(j*16+i*4)/(W*H);
        System.out.printf(Locale.ROOT,"flags=%d natural=%s path=%s RGB %.8g %.8g %.8g%n",flags,natural,path,out[0],out[1],out[2]);
        return out;
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            for(boolean natural:new boolean[]{false,true}) for(int flags:new int[]{49,33,37}) {
                double[] dry=signal("dry",flags,natural);
                double[] eye=signal("dive",flags,natural);
                double[] pool=signal("water",flags,natural);
                double[] pane=signal("pane",flags,natural);
                if(!natural && flags==49 && Math.abs(eye[2]/dry[2]-Math.exp(-.065*96))>1e-6)
                    throw new AssertionError("Incorrect ballistic depth");
                for(int i=0;i<3;++i)
                    if(!(dry[i]>.1 && eye[i]>=0 && pool[i]>=0 && pane[i]>=0 &&
                            Math.max(eye[i],Math.max(pool[i],pane[i]))<.02*dry[i]))
                        throw new AssertionError("Leaking sky component "+i);
            }
        } finally { NativeBridge.close(); }
        System.out.println("PASS open ocean attenuation with and without scattering and a window");
    }
}
