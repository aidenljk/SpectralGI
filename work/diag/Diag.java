import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class Diag {
    static final int W=240,H=160;
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.75f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y,float z0,float z1,int m,boolean up){
        vertex(q,x0,y,z0);
        if(up){ vertex(q,x0,y,z1); vertex(q,x1,y,z1); vertex(q,x1,y,z0);} else { vertex(q,x1,y,z0); vertex(q,x1,y,z1); vertex(q,x0,y,z1);}
        q.putInt(m);
    }
    static float[] cam(){ float[] c=new float[24]; c[0]=.6f;c[1]=1.6f;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.5f;c[13]=(float)W/H;c[15]=1;c[17]=0;c[23]=100; return c; }
    static double run(float[] c,int flags,int bounces,int frames){
        ByteBuffer lin=buffer(W*H*16);
        for(int i=0;i<frames;i++) NativeBridge.render(0,W,H,c,flags,bounces,0);
        NativeBridge.readLinear(lin);
        float[] o=new float[W*H*4]; lin.asFloatBuffer().get(o);
        double s=0; for(int y=H/2-2;y<=H/2+2;y++) for(int x=W/2-2;x<=W/2+2;x++) s+=o[4*(y*W+x)+1]; s/=25;
        return s;
    }
    public static void main(String[] a){
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,atlas);
            for(int spec : new int[]{0xff000000, 0xff00e6d0, 0xff00e628}) {
                ByteBuffer s=buffer(8), n=buffer(8);
                s.putInt(0xff000a28).putInt(spec).flip(); n.putInt(0xffff8080).putInt(0xffff8080).flip();
                NativeBridge.pbrAtlas(2,1,s,n);
                for(boolean lamp : new boolean[]{true}) {
                    NativeBridge.reset();
                    ByteBuffer q=buffer(200);
                    sheet(q,-40,40,0,-40,40,0,true);
                    int count=1;
                    if(lamp){ sheet(q,-1.5f,1.5f,3,-1.5f,1.5f,5|(16<<8),false); count=2; }
                    q.flip(); NativeBridge.section(0,0,0,q,count);
                    float[] c=cam();
                    double A=run(c,32,5,1200), B=run(c,32|1|64,2,1200), C=run(c,32|1,2,1200);
                    System.out.printf("spec %08x lamp %b: direct NEE %.6f  BSDF-only %.6f  NEE+MIS(2) %.6f  A/B %.4f  C/B %.4f%n",spec,lamp,A,B,C,A/B,C/B);
                }
            }
        } finally { NativeBridge.close(); }
    }
}
