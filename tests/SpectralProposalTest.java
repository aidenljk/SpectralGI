import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** Importance is a proposal only. Observe the same narrow emitter with
 * and without a pack hint on the same sampled path. A green-only result
 * or a display clamp would miss a density error in the other channels. */
public final class SpectralProposalTest {
    static final int W=96,H=64,N=W*H;
    static final int SAMPLES=Integer.getInteger("samples",64);
    static final String LINE="exp(-pow((lambda-538)/1.8,2))";
    static final String LIGHT="illuminant=80*"+LINE+"\n";
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void require(boolean ok,String label) { if(!ok) throw new AssertionError(label); }

    static void setup() {
        NativeBridge.reset();
        NativeBridge.offlineReset();
        ByteBuffer atlas=buffer(4).putInt(0,-1);
        NativeBridge.offlineAtlas(1,1,atlas);
        float[] white={1,1,1};
        SceneSnapshot scene=new SceneSnapshot();
        scene.hdriW=scene.hdriH=scene.atlasW=scene.atlasH=scene.atlasUvRows=1;
        scene.atlas=atlas;
        scene.hdri=white;
        NativeBridge.offlineHdri(1,1,white);
        ByteBuffer plane=buffer(100);
        for(int i=0;i<4;i++) plane.putFloat(i<2?-8:8).putFloat(0).putFloat(i==0||i==3?-8:8)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        plane.putInt(0).flip();
        scene.sections.add(new SceneSnapshot.Section(0,0,0,1,plane));
        scene.uploadRealtime();
        NativeBridge.offlineSection(0,0,0,plane.rewind(),1);
    }

    static double[] run(String name,String source,int device,int mode) throws Exception {
        // CPU readback adds to existing GPU samples. Start every measurement from zero.
        ByteBuffer film=buffer(16*N);
        float[] c=new float[32];
        c[1]=2; c[4]=1; c[6]=1; c[11]=1; c[12]=.15f; c[13]=(float)W/H;
        c[15]=-1; c[17]=1; c[18]=-1; c[23]=80; c[29]=1/.97f;
        c=GraphicsProgram.compile("spectralgi 1\n"+source).apply(c);
        if(device<0) {
            for(int i=0;i<SAMPLES;i++) NativeBridge.render(0,W,H,c,1|4|32,8,0);
            NativeBridge.readLinear(film);
        } else {
            float[] settings={0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,321,mode,.025f,.75f,.3f,0};
            NativeBridge.offlineBegin(W,H,settings,c,null,true);
            if(device==1) {
                NativeBridge.offlineCpuSchedule(0,SAMPLES);
                NativeBridge.offlineCpuStart(4);
                try {
                    long end=System.nanoTime()+90_000_000_000L;
                    while(NativeBridge.offlineCpuPasses()<SAMPLES && System.nanoTime()<end) Thread.sleep(15);
                    require(NativeBridge.offlineCpuPasses()>=SAMPLES,"CPU deadline");
                } finally { NativeBridge.offlineCpuStop(); }
                NativeBridge.offlineCpuRead(film,null,null,null);
            } else {
                for(int i=0;i<SAMPLES;) {
                    int count=mode<2?Math.min(8,SAMPLES-i):1;
                    NativeBridge.offlineRender(count,0,0,W,H);
                    i+=count;
                }
                NativeBridge.offlineRead(film,null,null,null,null);
            }
        }
        double[] stats=new double[4];
        for(int i=0;i<N;i++) {
            float n=film.getFloat(16*i+12);
            if(device==1 && n!=SAMPLES) throw new AssertionError("unexpected CPU sample count");
            require(n>0 && Float.isFinite(n),"empty or nonfinite film");
            for(int lane=0;lane<3;lane++) {
                double rgb=film.getFloat(16*i+4*lane)/(device<0?1:n);
                stats[lane]+=rgb/N;
                if(lane==1) stats[3]+=rgb*rgb/N;
            }
        }
        stats[3]=Math.sqrt(Math.max(0,stats[3]-stats[1]*stats[1]));
        System.out.printf(Locale.ROOT,"%s %s m%d RGB %.6f %.6f %.6f  sigma(green)=%.6f%n",name,
                device<0?"RT":device==0?"GPU":"CPU",mode,stats[0],stats[1],stats[2],stats[3]);
        return stats;
    }
    static void same(double[] a,double[] b,double tolerance,String what) {
        for(int i=0;i<3;i++) require(Math.abs(a[i]-b[i])<tolerance,what+" channel "+i);
    }
    public static void main(String[] args) throws Exception {
        NativeBridge.load();
        try {
            setup();
            double[] base=run("plain",LIGHT,0,0);
            require(base[1]>2 && base[0]<0 && base[2]<0,"expected a narrow green line");
            same(base,run("flat",LIGHT+"wavelength=value",0,0),.000001,"identity");
            same(base,run("zero",LIGHT+"wavelength=0",0,0),.000001,"zero");
            String hint=LIGHT+"wavelength="+LINE;
            double[] weighted=run("weighted",hint,0,0);
            same(base,weighted,.10,"mean changed");
            require(weighted[3]<base[3]*.5,"no variance reduction");
            same(weighted,run("weighted",hint,1,0),.035,"CPU");
            same(weighted,run("weighted",hint,-1,0),.035,"RT");
            if(Boolean.getBoolean("all")) {
                same(weighted,run("weighted",hint,0,1),.035,"branched");
                same(weighted,run("weighted",hint,0,2),.05,"BDPT");
            }
            double[] white=run("detuned","illuminant=value\nwavelength="+LINE,0,0);
            same(new double[]{1,1,1},white,.04,"support");
            same(base,run("restore",LIGHT,0,0),.000001,"stale table");
            System.out.println("PASS wavelength proposal, support, rebind, signed film and variance");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
