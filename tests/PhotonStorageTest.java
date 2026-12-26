import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

/** A small bright room with a long diffuse tail. At least one pass must grow
 * its map. The replay must replace the first attempt, with no double splats.
 * The next integrator and film start with fresh storage diagnostics. */
public final class PhotonStorageTest {
    static final int W=64,H=48;
    static ByteBuffer buffer(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }

    // Order the vertices so the normal points along sign*axis.
    static void plane(ByteBuffer q,int axis,int sign,float at,float radius,int word) {
        float[] xyz=new float[3];
        xyz[axis]=at;
        for(int i=0;i<4;i++) {
            int k=sign>0?i:3-i;
            xyz[(axis+1)%3]=8+(k==0||k==3?-radius:radius);
            xyz[(axis+2)%3]=8+(k<2?-radius:radius);
            q.putFloat(xyz[0]).putFloat(xyz[1]).putFloat(xyz[2])
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        q.putInt(word);
    }

    static void room() {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,buffer(4).putInt(0,-1));
        var q=buffer(700);
        for(int axis=0;axis<3;axis++) {
            plane(q,axis,1,5,3,0);
            plane(q,axis,-1,11,3,0);
        }
        plane(q,1,-1,10.9f,.5f,5|(1<<18)|(20<<19));
        NativeBridge.offlineSection(0,0,0,q.flip(),7);
    }

    static double sample(int mode,int iterations,boolean reset) {
        float[] c=new float[32];
        c[0]=c[1]=c[2]=8; c[5]=1; c[6]=-1; c[10]=1;
        c[12]=.4f; c[13]=(float)W/H; c[15]=1; c[18]=-1; c[23]=64; c[27]=1;
        float[] cfg={0,5,1,1,0,8,1,0,0,1,0,0,1,0,.012f,.065f,0,517,mode,.055f,.75f,.3f,0,0,0,0};
        NativeBridge.offlineBegin(W,H,cfg,c,null,reset);
        int[] before=NativeBridge.offlineOverflow();
        for(int n:before) if(n!=0) throw new AssertionError("Counters carried over "+Arrays.toString(before));
        for(int i=0;i<iterations;i++) NativeBridge.offlineRender(mode==0?16:1,0,0,W,H);
        var p=buffer(16*W*H);
        NativeBridge.offlineRead(p,null,null,null,null);
        double mean=0,peak=0;
        for(int i=0;i<W*H;i++) {
            double n=p.getFloat(16*i+12);
            if(n!=(mode==0?16:1)*iterations) throw new AssertionError("Passes "+n);
            double v=(.2126*p.getFloat(16*i)+.7152*p.getFloat(16*i+4)+.0722*p.getFloat(16*i+8))/n;
            mean+=v/(W*H);
            peak=Math.max(peak,v);
        }
        if(!(mean>.01) || !Double.isFinite(peak)) throw new AssertionError("Invalid film");
        int[] counts=NativeBridge.offlineOverflow();
        System.out.printf(Locale.ROOT,"mode %d mean %.7f peak %.6f counts %s%n",mode,mean,peak,Arrays.toString(counts));
        if(mode==3 && !(counts[1]>0 && counts[1]<iterations/2))
            throw new AssertionError("Expected complete replay and reuse of grown map");
        return mean;
    }

    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            room();
            double ref=sample(0,24,true);
            double map=sample(3,128,true);
            double again=sample(0,24,false); // switching estimators invalidates the previous film
            if(Math.abs(map/ref-1)>.03 || again!=ref) throw new AssertionError("Replay/film ownership "+map/ref);
            System.out.printf(Locale.ROOT,"PASS photon map replay, ratio to PT %.6f%n",map/ref);
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
