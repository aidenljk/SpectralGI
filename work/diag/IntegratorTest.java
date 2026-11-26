import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class IntegratorTest {
    static final int W=160, H=108;
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.5f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y0,float y1,float z0,float z1,int m,boolean up){
        if(up){ vertex(q,x0,y0,z0); vertex(q,x0,y1,z1); vertex(q,x1,y1,z1); vertex(q,x1,y0,z0); }
        else { vertex(q,x0,y0,z0); vertex(q,x1,y1,z0); vertex(q,x1,y1,z1); vertex(q,x0,y0,z1); }
        q.putInt(m);
    }
    static float[] camera(){ float[] c=new float[32]; c[0]=.6f;c[1]=1.6f;c[4]=-1;c[6]=1;c[11]=-1;c[12]=.6f;c[13]=(float)W/H;c[15]=1;c[17]=0;c[18]=-1;c[23]=100; return c; }
    static double roi(float[] img){ double s=0; for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++){ int i=4*(y*W+x); s+=img[i+1]/Math.max(1e-9f,img[i+3]); } return s; }
    static float[] settings(int integrator){ return new float[]{0,3,1,1,0,8, 0,0,0,1, 0,0,1,0, .012f,.5f,0,7, integrator,Float.parseFloat(System.getProperty("radius","0.05")),.75f,.3f,0}; }
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            ByteBuffer white=buffer(12); white.putInt(0x00ffffff).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            ByteBuffer q=buffer(600);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-1.5f,1.5f,3,3,-1.5f,1.5f,5|(24<<8),false);
            sheet(q,-.5f,.5f,1.2f,1.2f,-.5f,.5f,0,true);
            if(Boolean.getBoolean("glass")) { u=.8333f; sheet(q,-3,3,2.2f,2.2f,-3,3,1,true); sheet(q,-3,3,2.0f,2.0f,-3,3,1,false); u=.5f; }
            int quads=q.position()/100; q.flip();
            float[] cam=camera();
            NativeBridge.offlineAtlas(3,1,white);
            NativeBridge.offlineSection(0,0,0,q,quads);
            // GPU path tracing reference
            NativeBridge.offlineBegin(W,H,settings(0),cam,null,true);
            int refPasses=Integer.getInteger("ref",128);
            for(int i=0;i<refPasses;i++) NativeBridge.offlineRender(16,0,0,W,H);
            ByteBuffer r=buffer(W*H*16); NativeBridge.offlineRead(r,null,null,null,null);
            float[] ref=new float[W*H*4]; r.asFloatBuffer().get(ref);
            double rr=roi(ref);
            System.out.printf("PT reference: %d spp, ROI %.4f%n",refPasses*16,rr);
            String[] names={"","","BDPT","VCM","PPM","SPPM","MLT"};
            for(String name : System.getProperty("list","2,3,4,5,6").split(",")) {
                int k=Integer.parseInt(name.trim());
                NativeBridge.offlineBegin(W,H,settings(k),cam,null,true);
                long t0=System.nanoTime();
                ByteBuffer s=buffer(W*H*16);
                int gpuPasses=0;
                if(Boolean.getBoolean("gpu")) { while((System.nanoTime()-t0)/1e6<Integer.getInteger("ms",15000)) { NativeBridge.offlineRender(1,0,0,W,H); gpuPasses++; } NativeBridge.offlineRead(s,null,null,null,null); }
                else { NativeBridge.offlineCpuStart(Integer.getInteger("threads",10)); Thread.sleep(Integer.getInteger("ms",15000)); NativeBridge.offlineCpuStop(); NativeBridge.offlineCpuRead(s,null,null,null); }
                float[] img=new float[W*H*4]; s.asFloatBuffer().get(img);
                System.out.printf("%-5s %s %5d passes in %.1f s: ROI ratio to PT %.4f%n",names[k],Boolean.getBoolean("gpu")?"GPU":"CPU",Boolean.getBoolean("gpu")?gpuPasses:NativeBridge.offlineCpuPasses(),(System.nanoTime()-t0)*1e-9,roi(img)/rr);
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
