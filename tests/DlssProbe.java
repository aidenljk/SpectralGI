import dev.spectralgi.NativeBridge;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import javax.imageio.ImageIO;

public final class DlssProbe {
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.75f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y,float z0,float z1,int m,boolean up){
        u=m==1?.25f:.75f;
        vertex(q,x0,y,z0);
        if(up){ vertex(q,x0,y,z1); vertex(q,x1,y,z1); vertex(q,x1,y,z0);} else { vertex(q,x1,y,z0); vertex(q,x1,y,z1); vertex(q,x0,y,z1);}
        q.putInt(m);
    }
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(8); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2,1,atlas);
            ByteBuffer q=buffer(400);
            sheet(q,-40,40,0,-40,40,0,true);
            sheet(q,-1.5f,1.5f,3,-1.5f,1.5f,5|(16<<8),false);
            sheet(q,-6,-2,1.5f,-2,2,1,true);
            sheet(q,-6,-2,1f,-2,2,1,false);
            q.flip(); NativeBridge.section(0,0,0,q,4);
            int[] size=NativeBridge.dlss(2560,1600,0);
            System.out.println("status: "+NativeBridge.dlssStatus()+" size "+(size==null?"null":size[0]+"x"+size[1]));
            boolean require=Boolean.getBoolean("requireDlss");
            if(size==null) {
                if(require) throw new AssertionError(NativeBridge.dlssStatus());
                return;
            }
            System.out.println("range: opt "+size[0]+"x"+size[1]+" min "+size[2]+"x"+size[3]+" max "+size[4]+"x"+size[5]);
            float[] c=new float[32]; c[0]=.6f;c[1]=1.6f;c[2]=4;c[3]=0;c[4]=-.45f;c[5]=-.89f;c[6]=1;c[9]=0;c[10]=-.89f;c[11]=.45f;
            c[12]=.6f;c[13]=1.6f;c[14]=.5f;c[15]=.8f;c[16]=.3f;c[17]=1;c[23]=100;
            int[][] sizes={{1280,800},{1279,800},{1280,799},{1248,780},{1100,688},{1024,640},{960,600},{854,534},{853,533}};
            for(int[] s:sizes){
                NativeBridge.dlss(0,0,0); NativeBridge.dlss(2560,1600,0);
                for(int i=0;i<4;i++) NativeBridge.render(0,s[0],s[1],c,8|7,5,320);
                System.out.println(s[0]+"x"+s[1]+": active="+NativeBridge.dlssActive()+" "+NativeBridge.dlssStatus());
            }
            if(a.length==0) {
                if(require && !NativeBridge.dlssActive()) throw new AssertionError(NativeBridge.dlssStatus());
                return;
            }
            NativeBridge.dlss(0,0,0); NativeBridge.dlss(2560,1600,0);
            int W=size[0],H=size[1];
            double total=0; int n=0;
            for(int i=0;i<90;i++){ double ms=NativeBridge.render(0,W,H,c,8|7,5,320); if(i>=30){ total+=ms; n++; } }
            System.out.printf("DLSS frame %.2f ms (render %dx%d -> 2560x1600), status %s%n",total/n,W,H,NativeBridge.dlssStatus());
            if(require && !NativeBridge.dlssActive()) throw new AssertionError(NativeBridge.dlssStatus());
            ByteBuffer rgba=buffer(2560*1600*4);
            NativeBridge.readback(rgba);
            BufferedImage img=new BufferedImage(2560,1600,BufferedImage.TYPE_INT_RGB);
            for(int y=0;y<1600;y++) for(int x=0;x<2560;x++){ int i=4*(y*2560+x); int r=rgba.get(i)&255,g=rgba.get(i+1)&255,b=rgba.get(i+2)&255; img.setRGB(x,1599-y,(r<<16)|(g<<8)|b); }
            ImageIO.write(img,"png",new File(a[0]));
            NativeBridge.dlss(0,0,0);
            total=0; n=0;
            for(int i=0;i<90;i++){ double ms=NativeBridge.render(0,1280,800,c,8|7,5,320); if(i>=30){ total+=ms; n++; } }
            System.out.printf("OptiX denoiser frame %.2f ms at 1280x800%n",total/n);
        } finally { NativeBridge.close(); }
    }
}
