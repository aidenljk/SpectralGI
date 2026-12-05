import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class NrcProbe {
    static final int W=1280,H=800;
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.75f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y,float z0,float z1,int m,boolean up){
        vertex(q,x0,y,z0);
        if(up){ vertex(q,x0,y,z1); vertex(q,x1,y,z1); vertex(q,x1,y,z0);} else { vertex(q,x1,y,z0); vertex(q,x1,y,z1); vertex(q,x0,y,z1);}
        q.putInt(m);
    }
    static double[] run(float[] c,int flags,int frames){
        ByteBuffer lin=buffer(W*H*16);
        double t=0; int n=0;
        for(int i=0;i<frames;i++){ double ms=NativeBridge.render(0,W,H,c,flags,5,0); if(i>=frames-64){ t+=ms; n++; } }
        NativeBridge.readLinear(lin);
        float[] o=new float[W*H*4]; lin.asFloatBuffer().get(o);
        double s=0; for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++) s+=o[4*(y*W+x)+1];
        return new double[]{t/n,s};
    }
    public static void main(String[] a){
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,atlas);
            ByteBuffer q=buffer(400);
            sheet(q,-40,40,0,-40,40,0,true);
            sheet(q,-40,40,4,-40,40,0,false);
            sheet(q,-1,1,3.98f,-1,1,5|(40<<8),false);
            q.flip(); NativeBridge.section(0,0,0,q,3);
            float[] c=new float[32]; c[0]=6;c[1]=2;c[2]=0;c[3]=-.97f;c[4]=-.24f;c[5]=0;c[6]=0;c[7]=0;c[8]=-1;c[9]=-.24f;c[10]=.97f;c[11]=0;
            c[12]=.6f;c[13]=1.6f;c[15]=1;c[17]=0;c[23]=100;
            double[] off=run(c,1,300), on=run(c,1|128,300);
            System.out.printf("NRC off: %.2f ms, ROI radiance %.1f%nNRC on:  %.2f ms, ROI radiance %.1f (ratio %.4f)%n",off[0],off[1],on[0],on[1],on[1]/off[1]);
        } finally { NativeBridge.close(); }
    }
}
