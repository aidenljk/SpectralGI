import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class DlssStability {
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void flat(ByteBuffer q,float x0,float x1,float z0,float z1,float u){
        float[][] v={{x0,0,z0},{x0,0,z1},{x1,0,z1},{x1,0,z0}};
        for(float[] p:v) q.putFloat(p[0]).putFloat(p[1]).putFloat(p[2]).putFloat(u).putFloat(.5f).putInt(-1);
        q.putInt(0);
    }
    public static void main(String[] a){
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8); atlas.putInt(0xff202020).putInt(0xffe0e0e0).flip();
            NativeBridge.atlas(2,1,atlas);
            ByteBuffer q=buffer(100*400);
            boolean hz=Boolean.getBoolean("horizontal");
            for(int i=0;i<400;i++) { if(hz) flat(q,-10,10,-10+.05f*i,-10+.05f*(i+1),(i&1)==0?.25f:.75f); else flat(q,-10+.05f*i,-10+.05f*(i+1),-10,10,(i&1)==0?.25f:.75f); }
            q.flip(); NativeBridge.section(0,0,0,q,400);
            int[] s=NativeBridge.dlss(2560,1600,Integer.getInteger("mode",0));
            float[] c=new float[32]; c[0]=.3f;c[1]=3;c[2]=4;c[3]=0;c[4]=-.6f;c[5]=-.8f;c[6]=1;c[9]=0;c[10]=Boolean.getBoolean("mirrored")?-.8f:.8f;c[11]=Boolean.getBoolean("mirrored")?.6f:-.6f;   // up: the game's basis (right x up = -forward) unless -Dmirrored=true
            c[12]=.5f;c[13]=1.6f;c[14]=.5f;c[15]=.8f;c[16]=.3f;c[17]=1;c[23]=100;
            ByteBuffer prev=buffer(2560*1600*4), cur=buffer(2560*1600*4);
            double sum=0; int n=0;
            for(int i=0;i<140;i++){
                NativeBridge.render(0,s[0],s[1],c,Integer.getInteger("flags",8|1),Integer.getInteger("bounces",5),0);
                if(i>=100){
                    NativeBridge.readback(cur);
                    if(i>100){ long d=0; for(int y=500;y<1100;y+=2) for(int x=800;x<1760;x+=2){ int k=4*(y*2560+x); d+=Math.abs((cur.get(k+1)&255)-(prev.get(k+1)&255)); } sum+=d/(300.0*480); n++; }
                    ByteBuffer t=prev; prev=cur; cur=t;
                }
            }
            System.out.printf("static frame-to-frame mean |diff| (8-bit green): %.3f%n",sum/n);
        } finally { NativeBridge.close(); }
    }
}
