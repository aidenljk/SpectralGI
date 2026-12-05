import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class CausticRace {
    static final int W=200, H=140;
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.5f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y0,float y1,float z0,float z1,int m,boolean up){
        if(up){ vertex(q,x0,y0,z0); vertex(q,x0,y1,z1); vertex(q,x1,y1,z1); vertex(q,x1,y0,z0); }
        else { vertex(q,x0,y0,z0); vertex(q,x1,y1,z0); vertex(q,x1,y1,z1); vertex(q,x0,y0,z1); }
        q.putInt(m);
    }
    static float[] settings(int integrator,int manifold){ return new float[]{0,3,1,1,0,8, 0,0,0,1, 0,0,1,0, .012f,.5f,0,7, integrator,Float.parseFloat(System.getProperty("radius","0.05")),.75f,.3f,manifold}; }
    static float[] mean(ByteBuffer b){ float[] raw=new float[W*H*4]; b.asFloatBuffer().get(raw); float[] m=new float[W*H]; for(int i=0;i<W*H;i++) m[i]=raw[4*i+3]>0?raw[4*i+1]/raw[4*i+3]:0; return m; }
    static String metrics(float[] img,float[] ref){
        double se=0,sr=0,si=0; int n=0;
        for(int y=H/4;y<H-H/4;y++) for(int x=W/4;x<W-W/4;x++){ int i=y*W+x; double d=img[i]-ref[i]; se+=d*d; sr+=ref[i]; si+=img[i]; n++; }
        return String.format("relative RMSE %.4f, ROI mean ratio %.4f",Math.sqrt(se/n)/(sr/n),si/sr);
    }
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            ByteBuffer atlas=buffer(12); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            ByteBuffer q=buffer(300);
            sheet(q,-40,40,0,0,-40,40,0,true);
            sheet(q,-40,40,2,2,-40,40,3,true);
            int quads=q.position()/100; q.flip();
            float[] c=new float[32]; c[0]=0;c[1]=4f;c[2]=0; c[3]=0;c[4]=-.96f;c[5]=-.28f; c[6]=1;c[7]=0;c[8]=0; c[9]=0;c[10]=-.28f;c[11]=.96f;
            c[12]=.5f;c[13]=(float)W/H; c[14]=.35f;c[15]=.92f;c[16]=.17f; c[17]=1f; c[18]=10f; c[23]=100;
            NativeBridge.offlineAtlas(3,1,atlas);
            NativeBridge.offlineSection(0,0,0,q,quads);
            long budget=Long.getLong("ms",10000L);
            // reference: path tracing with manifold sampling, long run
            NativeBridge.offlineBegin(W,H,settings(0,1),c,null,true);
            for(int i=0;i<Integer.getInteger("ref",2048);i++) NativeBridge.offlineRender(16,0,0,W,H);
            ByteBuffer b=buffer(W*H*16); NativeBridge.offlineRead(b,null,null,null,null);
            float[] ref=mean(b);
            for(int manifold=0;manifold<2;++manifold){
                NativeBridge.offlineBegin(W,H,settings(0,manifold),c,null,true);
                long t0=System.nanoTime(); int spp=0;
                while((System.nanoTime()-t0)/1_000_000<budget){ NativeBridge.offlineRender(16,0,0,W,H); spp+=16; }
                ByteBuffer g=buffer(W*H*16); NativeBridge.offlineRead(g,null,null,null,null);
                System.out.printf("PT %s (GPU, %d ms): %d spp, %s%n",manifold==1?"+ manifold":"         ",budget,spp,metrics(mean(g),ref));
            }
            String[] names={"","","BDPT","VCM","PPM","SPPM","MLT"};
            for(String k : System.getProperty("list","3,2").split(",")){
                int id=Integer.parseInt(k.trim());
                NativeBridge.offlineBegin(W,H,settings(id,1),c,null,true);
                NativeBridge.offlineCpuStart(Integer.getInteger("threads",10));
                Thread.sleep(budget);
                NativeBridge.offlineCpuStop();
                ByteBuffer s=buffer(W*H*16); NativeBridge.offlineCpuRead(s,null,null,null);
                System.out.printf("%-4s (CPU, %d ms, manifold switch on): %d iterations, %s%n",names[id],budget,NativeBridge.offlineCpuPasses(),metrics(mean(s),ref));
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
