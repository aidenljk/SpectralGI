import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class OfflineTest {
    static final int W=240, H=160;
    static ByteBuffer buffer(int n){ return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u=.75f;
    static void vertex(ByteBuffer q,float x,float y,float z){ q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    static void sheet(ByteBuffer q,float x0,float x1,float y0,float y1,float z0,float z1,int m,boolean up){
        if(up){ vertex(q,x0,y0,z0); vertex(q,x0,y1,z1); vertex(q,x1,y1,z1); vertex(q,x1,y0,z0); }
        else { vertex(q,x0,y0,z0); vertex(q,x1,y1,z0); vertex(q,x1,y1,z1); vertex(q,x0,y0,z1); }
        q.putInt(m);
    }
    static float[] camera(float x,float height,float fov){
        float[] c=new float[32]; c[0]=x;c[1]=height;c[4]=-1;c[6]=1;c[11]=-1;c[12]=fov;c[13]=(float)W/H;c[15]=1;c[17]=0;c[18]=-1;c[23]=100;
        return c;
    }
    static double roi(float[] img,boolean divide){
        double s=0; for(int y=H/5;y<H-H/5;y++) for(int x=W/5;x<W-W/5;x++){ int i=4*(y*W+x); s+=divide?img[i+1]/Math.max(1,img[i+3]):img[i+1]; } return s;
    }
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            ByteBuffer white=buffer(8); white.putInt(0x00ffffff).putInt(0xffbbbbbb).flip();
            ByteBuffer q=buffer(300);
            sheet(q,-40,40,0,0,-40,40,0,true);
            if(!Boolean.getBoolean("nolamp")) sheet(q,-1.5f,1.5f,3,3,-1.5f,1.5f,5|(24<<8),false);
            if(!Boolean.getBoolean("noocc")) sheet(q,-.5f,.5f,1.2f,1.2f,-.5f,.5f,0,true);
            int quads=q.position()/100; q.flip();
            float[] cam=camera(.6f,1.6f,.5f); if(Boolean.getBoolean("up")){ cam[1]=.5f; cam[4]=1; cam[11]=1; cam[12]=.3f; }
            // real-time reference mode (progressive, unbounded with roulette)
            NativeBridge.atlas(2,1,white); white.rewind();
            NativeBridge.section(0,0,0,q,quads); q.rewind();
            int rtFlags=Integer.getInteger("rtflags",1|32), frames=Integer.getInteger("frames",1500); for(int i=0;i<frames;i++) NativeBridge.render(0,W,H,cam,rtFlags,5,0);
            ByteBuffer lin=buffer(W*H*16); NativeBridge.readLinear(lin);
            float[] ref=new float[W*H*4]; lin.asFloatBuffer().get(ref);
            // offline spectral path tracer, strict
            NativeBridge.offlineAtlas(2,1,white);
            NativeBridge.offlineSection(0,0,0,q,quads);
            float[] settings={Integer.getInteger("depth",0),3,1,1,0,0, 0,0,0,1, 0,0,1,0, .01f,.5f,Float.parseFloat(System.getProperty("dbg","0")),Integer.getInteger("seed",7)};
            NativeBridge.offlineBegin(W,H,settings,cam,null,true);
            double ms=0;
            long t0=System.nanoTime();
            int passes=Integer.getInteger("passes",64); for(int i=0;i<passes;i++) ms+=NativeBridge.offlineRender(16,0,0,W,H);
            ByteBuffer sum=buffer(W*H*16), sq=buffer(W*H*16), alb=buffer(W*H*16), nor=buffer(W*H*16);
            NativeBridge.offlineRead(sum,sq,alb,nor,null);
            float[] off=new float[W*H*4]; sum.asFloatBuffer().get(off);
            if(Boolean.getBoolean("cpuTest")){ ByteBuffer cs=buffer(W*H*16); NativeBridge.offlineCpuStart(Integer.getInteger("threads",8)); Thread.sleep(Integer.getInteger("cpuMs",20000)); NativeBridge.offlineCpuStop(); NativeBridge.offlineCpuRead(cs,null,null,null); float[] cpu=new float[W*H*4]; cs.asFloatBuffer().get(cpu); System.out.printf("CPU spp at centre %.0f; CPU / GPU ROI mean (green): %.4f%n",cpu[4*(H/2*W+W/2)+3],roi(cpu,true)/roi(off,true)); }
            System.out.printf("offline 1024 spp: %.1f ms GPU (%.1f s wall); spp at centre %.0f%n",ms,(System.nanoTime()-t0)*1e-9,off[4*(H/2*W+W/2)+3]);
            System.out.printf("offline spectral strict / real-time reference ROI (green): %.4f (offline %.4f)%n",roi(off,true)/roi(ref,false),roi(off,true)); StringBuilder sb=new StringBuilder("cols:"); for(int x0=0;x0<W;x0+=24){ double so=0,sr=0; for(int y=H/5;y<H-H/5;y++) for(int x=x0;x<x0+24;x++){ int i=4*(y*W+x); so+=off[i+1]/Math.max(1,off[i+3]); sr+=ref[i+1]; } sb.append(String.format(" %.3f",so/sr)); } System.out.println(sb);
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
