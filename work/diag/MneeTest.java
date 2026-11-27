import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class MneeTest {
    static final int W=200, H=140;
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.5f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y0,float y1,float z0,float z1,int m,boolean up){
        if(up){ vertex(q,x0,y0,z0); vertex(q,x0,y1,z1); vertex(q,x1,y1,z1); vertex(q,x1,y0,z0); }
        else { vertex(q,x0,y0,z0); vertex(q,x1,y1,z0); vertex(q,x1,y1,z1); vertex(q,x0,y0,z1); }
        q.putInt(m);
    }
    // x-facing wall at x (facing +x when plusX), z-facing wall at z
    static void wall(ByteBuffer q,float x,float y0,float y1,float z0,float z1,boolean plusX){
        if(plusX){ vertex(q,x,y0,z0); vertex(q,x,y1,z0); vertex(q,x,y1,z1); vertex(q,x,y0,z1); } else { vertex(q,x,y0,z0); vertex(q,x,y0,z1); vertex(q,x,y1,z1); vertex(q,x,y1,z0); }
        q.putInt(0);
    }
    static void wallZ(ByteBuffer q,float z,float y0,float y1,float x0,float x1,boolean plusZ){
        if(plusZ){ vertex(q,x0,y0,z); vertex(q,x1,y0,z); vertex(q,x1,y1,z); vertex(q,x0,y1,z); } else { vertex(q,x0,y0,z); vertex(q,x0,y1,z); vertex(q,x1,y1,z); vertex(q,x1,y0,z); }
        q.putInt(0);
    }
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(12); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            ByteBuffer q=buffer(1500);
            float lift=Float.parseFloat(System.getProperty("lift","0"));   // pool height (float precision of the manifold solve)
            sheet(q,-40,40,lift,lift,-40,40,0,true);                 // pool floor
            sheet(q,-40,40,lift+2,lift+2,-40,40,3,true);             // water surface (kind 3)
            if(Boolean.getBoolean("walls")) {
                // a pool 6 x 6 blocks: water only inside, rim at the water height, walls facing inwards
                q.clear();
                sheet(q,-40,40,lift,lift,-40,40,0,true);
                sheet(q,-3,3,lift+2,lift+2,-3,3,3,true);
                sheet(q,-40,-3,lift+2,lift+2,-40,40,0,true); sheet(q,3,40,lift+2,lift+2,-40,40,0,true);
                sheet(q,-3,3,lift+2,lift+2,-40,-3,0,true); sheet(q,-3,3,lift+2,lift+2,3,40,0,true);
                wall(q,-3,lift,lift+2,-3,3,true); wall(q,3,lift,lift+2,-3,3,false);
                wallZ(q,-3,lift,lift+2,-3,3,true); wallZ(q,3,lift,lift+2,-3,3,false);
            }
            int quads=q.position()/100; q.flip();
            float[] c=new float[32]; c[0]=0;c[1]=4f;c[2]=0; c[3]=0;c[4]=-.96f;c[5]=-.28f; c[6]=1;c[7]=0;c[8]=0; c[9]=0;c[10]=-.28f;c[11]=.96f;
            c[12]=.5f;c[13]=(float)W/H; c[14]=.35f;c[15]=.92f;c[16]=.17f; c[17]=1f; c[18]=Float.parseFloat(System.getProperty("time","10")); c[23]=100;
            float[] s={0,3,1,1,0,8, 0,0,0,1, 0,0,1,0, .012f,.5f,0,7, 0,.05f,.75f,.3f,0,0,0};
            if(Boolean.getBoolean("under")) { c[1]=1.4f; c[19]=1; s[23]=3; }
            if(Boolean.getBoolean("walls")) { c[0]=1.5f; c[1]=1.2f; c[2]=0; c[3]=-1; c[4]=-.35f; c[5]=0; c[6]=0; c[7]=0; c[8]=-1; c[9]=-.35f; c[10]=1; c[11]=0;
                float l1=(float)Math.sqrt(1+.35*.35); c[3]/=l1; c[4]/=l1; c[9]/=l1; c[10]/=l1; c[19]=1; s[23]=3; }
            c[1]+=lift;    // camera under the surface (y 2), looking at the floor
            NativeBridge.offlineAtlas(3,1,atlas);
            NativeBridge.offlineSection(0,0,0,q,quads);
            int passes=Integer.getInteger("passes",64);
            for(int manifold=0;manifold<2;++manifold){
                s[22]=manifold;
                NativeBridge.offlineBegin(W,H,s,c,null,true);
                double ms=0; for(int i=0;i<passes;i++) ms+=NativeBridge.offlineRender(16,0,0,W,H);
                ByteBuffer b=buffer(W*H*16), sq=buffer(W*H*16); NativeBridge.offlineRead(b,sq,null,null,null);
                float[] img=new float[W*H*4]; b.asFloatBuffer().get(img);
                float[] v=new float[W*H*4]; sq.asFloatBuffer().get(v);
                double sum=0, var=0; int n=0;
                for(int y=H/4;y<H-H/4;y++) for(int x=W/4;x<W-W/4;x++){ int i=4*(y*W+x); double m=img[i+1]/img[i+3]; sum+=m; var+=Math.max(0,v[i+1]/v[i+3]-m*m)/v[i+3]; n++; }   // sumSq = (r^2, g^2, b^2, n)
                System.out.printf("manifold %d: %d spp in %.0f ms, ROI mean green %.5f, relative std error of the ROI mean %.5f%n",manifold,passes*16,ms,sum/n,Math.sqrt(var)/sum);
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
