import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class NrcGlass {
    static final int W=640,H=400;
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.75f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y,float z0,float z1,int m,boolean up){
        u=(m==1||m==2)?.25f:.75f;
        vertex(q,x0,y,z0);
        if(up){ vertex(q,x0,y,z1); vertex(q,x1,y,z1); vertex(q,x1,y,z0);} else { vertex(q,x1,y,z0); vertex(q,x1,y,z1); vertex(q,x0,y,z1);}
        q.putInt(m);
    }
    static double run(float[] c,int flags){
        ByteBuffer lin=buffer(W*H*16);
        double s=0;
        for(int k=0;k<12;k++){
            for(int i=0;i<64;i++) NativeBridge.render(0,W,H,c,flags,12,0);
            NativeBridge.readLinear(lin);
            float[] o=new float[W*H*4]; lin.asFloatBuffer().get(o);
            for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) s+=o[4*(y*W+x)+1];
        }
        return s;
    }
    public static void main(String[] a){
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,atlas);
            String[] names={"open floor, sun","floor under a roof, sun (indirect)","floor under glass slab, sun"};
            for(int sc=0;sc<3;sc++){
                NativeBridge.reset();
                ByteBuffer q=buffer(500);
                sheet(q,-40,40,0,-40,40,0,true);
                if(sc==1){ sheet(q,-6,6,3,-6,6,0,true); sheet(q,-6,6,2.99f,-6,6,0,false); } if(sc==2){ sheet(q,-40,40,2,-40,40,1,true); sheet(q,-40,40,1.5f,-40,40,1,false); }
                
                
                int n=q.position()/100; q.flip(); NativeBridge.section(0,0,0,q,n);
                float[] c=new float[24]; c[0]=.6f;c[1]=1.2f;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.6f;c[13]=(float)W/H;c[14]=.6f;c[15]=.8f;c[17]=1;c[19]=0;c[23]=100;
                double off=run(c,1), on=run(c,1|128);
                System.out.printf("%s: NRC on/off %.4f%n",names[sc],on/off);
            }
        } finally { NativeBridge.close(); }
    }
}
