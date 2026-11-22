import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class DlssSizes {
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(.75f).putFloat(.5f).putInt(-1); }
    public static void main(String[] a){
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,atlas);
            ByteBuffer q=buffer(100);
            vertex(q,-40,0,-40); vertex(q,-40,0,40); vertex(q,40,0,40); vertex(q,40,0,-40); q.putInt(0);
            q.flip(); NativeBridge.section(0,0,0,q,1);
            float[] cam=new float[32]; cam[0]=.6f;cam[1]=1.6f;cam[2]=4;cam[4]=-.45f;cam[5]=-.89f;cam[6]=1;cam[10]=-.89f;cam[11]=.45f;
            cam[12]=.6f;cam[13]=1.6f;cam[15]=.8f;cam[17]=1;cam[23]=100;
            int[][] sizes={{1280,800}};
            for(int[] s:sizes){
                NativeBridge.dlss(0,0,0);
                int[] r=NativeBridge.dlss(2560,1600,0);
                if(r==null){ System.out.println("configure failed: "+NativeBridge.dlssStatus()); return; }
                for(int i=0;i<4;i++) NativeBridge.render(0,s[0],s[1],cam,8|7,5,0);
                System.out.println(s[0]+"x"+s[1]+": active="+NativeBridge.dlssActive()+" | "+NativeBridge.dlssStatus());
            }
        } finally { NativeBridge.close(); }
    }
}
