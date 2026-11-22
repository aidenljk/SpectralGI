import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class Diag2 {
    static final int W=240,H=160;
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.75f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y,float z0,float z1,int m,boolean up){
        u=m==1?.25f:.75f;
        vertex(q,x0,y,z0);
        if(up){ vertex(q,x0,y,z1); vertex(q,x1,y,z1); vertex(q,x1,y,z0);} else { vertex(q,x1,y,z0); vertex(q,x1,y,z1); vertex(q,x0,y,z1);}
        q.putInt(m);
    }
    static double run(float[] c,int flags,int bounces,int frames){
        ByteBuffer lin=buffer(W*H*16);
        for(int i=0;i<frames;i++) NativeBridge.render(0,W,H,c,flags,bounces,0);
        NativeBridge.readLinear(lin);
        float[] o=new float[W*H*4]; lin.asFloatBuffer().get(o);
        double s=0; for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) s+=o[4*(y*W+x)+1];
        return s;
    }
    public static void main(String[] a){
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,atlas);
            NativeBridge.reset();
            ByteBuffer q=buffer(300);
            sheet(q,-40,40,0,-40,40,0,true);
            sheet(q,-40,40,4,-40,40,3,true);
            sheet(q,-1.5f,1.5f,7,-1.5f,1.5f,5|(24<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,3);
            float[] c=new float[24]; c[0]=.6f;c[1]=2.5f;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.6f;c[13]=(float)W/H;c[15]=1;c[17]=0;c[19]=1;c[23]=100;
            for(int rep=0;rep<2;rep++) {
                double A=run(c,1,5,900), B=run(c,1|64,5,900);
                double Ar=run(c,1|32,5,1500), Br=run(c,1|64|32,5,1500);
                System.out.printf("rep %d: real-time NEE %.3f BSDF %.3f ratio %.4f | reference NEE %.3f BSDF %.3f ratio %.4f%n",rep,A,B,A/B,Ar,Br,Ar/Br);
            }
        } finally { NativeBridge.close(); }
    }
}
