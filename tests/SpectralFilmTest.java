import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** End-to-end energy and spatial selection on a metal under white radiance.
 * The two halves have identical texture and geometry. Only the shader's
 * spatial tag distinguishes the layers. No game classes are loaded. */
public final class SpectralFilmTest {
    static final int W=64,H=40,N=W*H;
    static final int SAMPLES=Integer.getInteger("samples",160);
    static final String COAT="""
            tag = 180 * step(0.5,uv.x)
            film = vec3(tag,2.36 + 10000 / (lambda*lambda),1-step(.1,abs(metal_id-230)))
            """;
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String id) { if(!ok) throw new AssertionError(id); }
    static SceneSnapshot setup() {
        SceneSnapshot scene=new SceneSnapshot();
        scene.atlasW=scene.atlasH=scene.atlasUvRows=scene.pbrW=scene.pbrH=1;
        scene.hdriW=scene.hdriH=1;
        scene.atlas=memory(4).putInt(0,-1);
        scene.spec=memory(4).putInt(0,0xff000000 | 230<<8 | 200);
        scene.normal=memory(4).putInt(0,0xffff8080);
        scene.hdri=new float[]{1,1,1};
        ByteBuffer floor=memory(100);
        for(int i=0;i<4;i++) {
            int x=i<2?-1:1,z=i==0||i==3?-1:1;
            floor.putFloat(x*6).putFloat(0).putFloat(z*6).putFloat(.5f+x*.4f).putFloat(.5f+z*.4f).putInt(-1);
        }
        floor.putInt(0).flip();
        scene.sections.add(new SceneSnapshot.Section(0,0,0,1,floor));
        scene.uploadRealtime();
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,scene.atlas);
        NativeBridge.offlinePbr(1,1,scene.spec,scene.normal);
        NativeBridge.offlineHdri(1,1,scene.hdri);
        NativeBridge.offlineSection(0,0,0,floor,1);
        return scene;
    }
    static double[] run(String name,String program,int mode,boolean cpu,boolean sky) throws Exception {
        // CPU readback adds to existing GPU samples. Start every measurement from zero.
        ByteBuffer data=memory(N*16);
        float[] c=new float[32]; c[1]=2; c[4]=sky?1:-1; c[6]=1; c[11]=sky?1:-1;
        c[12]=.15f; c[13]=(float)W/H; c[15]=-1; c[17]=1; c[18]=-1; c[23]=80; c[29]=1/.97f;
        c=GraphicsProgram.compile("spectralgi 1\n"+program).apply(c);
        if(mode<0) {
            for(int i=0;i<SAMPLES;i++) NativeBridge.render(0,W,H,c,1|4|32,8,0);
            NativeBridge.readLinear(data);
        } else {
            float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17,mode,.025f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(cpu) {
                NativeBridge.offlineCpuSchedule(0,SAMPLES);
                NativeBridge.offlineCpuStart(6);
                try {
                    long end=System.nanoTime()+90_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<SAMPLES && System.nanoTime()<end) Thread.sleep(15);
                    check(NativeBridge.offlineCpuPasses()>=SAMPLES,"CPU deadline");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(data,null,null,null);
            } else {
                int step=mode<2?8:1;
                for(int i=0;i<SAMPLES;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
                NativeBridge.offlineRead(data,null,null,null,null);
            }
        }
        double[] rgb=new double[6];
        for(int i=0;i<N;i++) {
            float w=data.getFloat(16*i+12);
            if(cpu && w!=SAMPLES) throw new AssertionError("unexpected CPU sample count");
            check(w>0,"empty film");
            for(int k=0;k<3;k++) rgb[k+(i%W<W/2?0:3)]+=data.getFloat(16*i+4*k)/(mode<0?1:w)/(N/2);
        }
        System.out.printf("%s %d %s  %.6f %.6f %.6f   %.6f %.6f %.6f%n",name,mode,cpu?"CPU":mode<0?"RT":"GPU",
                rgb[0],rgb[1],rgb[2],rgb[3],rgb[4],rgb[5]);
        return rgb;
    }
    static void same(String msg,double[] a,double[] b,double factor,double tolerance) {
        for(int k=0;k<a.length;k++) check(Math.abs(a[k]*factor-b[k])<tolerance,msg+" channel "+k);
    }
    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        NativeBridge.load();
        try {
            setup();
            double[] base=run("uncoated","",0,false,false);
            same("identity",base,run("identity","conductor=value\nfilm=value\nsensor=value",0,false,false),1,.002);
            double[] film=run("film",COAT,0,false,false);
            double diff=0;
            for(int k=0;k<3;k++) {
                check(Math.abs(base[k]-film[k])<.004,"unselected material");
                diff+=Math.abs(film[k]-film[k+3]);
            }
            check(diff>.15,"expected visible interference");
            same("CPU",film,run("film",COAT,0,true,false),1,.012);
            same("RT",film,run("film",COAT,-1,false,false),1,.015);
            String measured=COAT+"sensor=value*.31\n";
            for(int mode:Boolean.getBoolean("all")?new int[]{0,1,2,3,4,5,7,6}:new int[]{0,2})
                same("detector "+mode,film,run("detector",measured,mode,false,false),.31,mode==6?.025:.012);
            same("RT sensor",film,run("detector",measured,-1,false,false),.31,.012);
            double[] dark=run("matched","conductor=vec3(1,0,1)",0,false,false);
            same("matched",base,dark,0,1.e-5);
            double[] sky=run("sky","sensor=value*.28",0,false,true);
            check(sky[1]>.24 && sky[1]<.33,"sensor on environment");
            same("RT sky",sky,run("sky","sensor=value*.28",-1,false,true),1,.009);
            System.out.println("PASS tagged film, substrate, detector and sky across transport paths");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
