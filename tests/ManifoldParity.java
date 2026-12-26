import dev.spectralgi.NativeBridge;
import dev.spectralgi.OfflineSettings;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;

/** Compare the planar-water manifold estimator to guided PT in independent pairs.
 * Raw signed film, all bounces. The 4 x 3 cells start at the bottom left of the film.
 * With no input, builds a shallow strip of wall at the waterline. Pass a
 * .sgscene to compare a captured world, or -Dcpu=true to use Embree.
 * Run in a scratch directory and pass -Ddump=true for the per-seed RGB arrays. */
public final class ManifoldParity {
    static final int W=Integer.getInteger("width",96), H=Integer.getInteger("height",60);
    static final int SPP=Integer.getInteger("samples",256), RUNS=Integer.getInteger("runs",8);
    static final int FIRST=Integer.getInteger("first",0), CELLS=13;
    static final boolean DUMP=Boolean.getBoolean("dump");
    static final ByteBuffer FILM=ByteBuffer.allocateDirect(W*H*16).order(ByteOrder.nativeOrder());

    static final boolean CPU=Boolean.getBoolean("cpu");
    static void quad(ByteBuffer dst,int material,float x0,float x1,float y0,float y1) {
        for(int i=0;i<4;i++)
            dst.putFloat(i<2?x0:x1).putFloat(i<2?y0:y1).putFloat(i==0||i==3?-10:10)
               .putFloat(.5f).putFloat(.5f).putInt(-1);
        dst.putInt(material);
    }
    static SceneSnapshot waterline() {
        var s=new SceneSnapshot();
        float top=Float.parseFloat(System.getProperty("level","63.8879"));
        s.camera[0]=-9.6f; s.camera[1]=top-.039f;
        s.camera[3]=-1; s.camera[8]=-1; s.camera[10]=1;
        s.camera[12]=.075f; s.camera[14]=.49153456f; s.camera[15]=.8708581f;
        s.camera[17]=1; s.camera[18]=10322.96f; s.camera[19]=1; s.camera[23]=96;
        s.cameraMedium=0x3f76e403;
        s.atlasW=s.atlasH=1;
        s.atlas=ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).putInt(0,0xffb4b4b4);
        var q=ByteBuffer.allocateDirect(400).order(ByteOrder.nativeOrder());
        quad(q,0,-10,10,top-3,top-3);
        quad(q,0,-10,-10,top,top-3);
        quad(q,s.cameraMedium,-10,10,top,top);
        if(Boolean.getBoolean("glass")) quad(q,1,-12,-12,top+8,top);
        s.sections.add(new SceneSnapshot.Section(0,0,0,q.position()/100,q.flip()));
        return s;
    }

    static double[] render(SceneSnapshot scene,int trial,boolean manifold) throws Exception {
        Properties p=new Properties();
        p.setProperty("mode","MANUAL");
        p.setProperty("integrator","PATH");
        p.setProperty("devices",CPU?"CPU":"GPU");
        p.setProperty("strict","true");
        p.setProperty("seed",""+(19349+trial*809));
        p.setProperty("waterDispersion",System.getProperty("disp","false"));
        p.setProperty("volumes",System.getProperty("volumes","true"));
        p.setProperty("manifold",Boolean.toString(manifold));
        float[] settings=OfflineSettings.load(p).toNative(scene.cameraMedium);
        if(settings[22]!=(manifold?1:0)||settings[9]!=1||settings[18]!=0) throw new AssertionError("configuration");
        NativeBridge.offlineBegin(W,H,settings,scene.camera,null,true);
        double ms=0;
        if(CPU) {
            long start=System.nanoTime();
            NativeBridge.offlineCpuSchedule(0,SPP);
            NativeBridge.offlineCpuStart(Integer.getInteger("threads",8));
            try {
                while(NativeBridge.offlineCpuPasses()<SPP) {
                    if(System.nanoTime()-start>120_000_000_000L) throw new AssertionError("CPU timeout");
                    Thread.sleep(5);
                }
            } finally { NativeBridge.offlineCpuStop(); }
            ms=(System.nanoTime()-start)*1.e-6;
            // CPU readback adds into the target to support hybrid films.
            for(int i=0;i<FILM.capacity();i+=8) FILM.putLong(i,0);
            NativeBridge.offlineCpuRead(FILM,null,null,null);
        } else {
            for(int n=0;n<SPP;n+=16) ms+=NativeBridge.offlineRender(Math.min(16,SPP-n),0,0,W,H);
            NativeBridge.offlineRead(FILM,null,null,null,null);
        }
        var data=FILM.asFloatBuffer();
        var out=DUMP?ByteBuffer.allocate(W*H*12).order(ByteOrder.LITTLE_ENDIAN):null;
        var result=new double[CELLS];
        for(int i=0;i<W*H;i++) {
            float count=data.get(i*4+3);
            if(count!=SPP) throw new AssertionError("sample count "+count);
            float r=data.get(i*4)/count, g=data.get(i*4+1)/count, b=data.get(i*4+2)/count;
            double y=(.2126*r+.7152*g+.0722*b)/(W*H);
            if(!Double.isFinite(y)) throw new AssertionError("non-finite film");
            result[0]+=y;
            result[1+(i%W)*4/W+4*((i/W)*3/H)]+=12*y;
            if(DUMP) out.putFloat(r).putFloat(g).putFloat(b);
        }
        String label=manifold?"manifold":"plain";
        if(DUMP) Files.write(Path.of(label+"-"+trial+".f32"),out.array());
        System.out.printf(Locale.ROOT,"%3d %-8s mean %.8f %s %.0f ms%n",trial,label,result[0],CPU?"CPU":"GPU",ms);
        return result;
    }

    public static void main(String[] args) throws Exception {
        if(W%4!=0 || H%3!=0 || RUNS<2 || SPP<1) throw new IllegalArgumentException("test dimensions");
        NativeBridge.loadOffline();
        var scene=args.length==0?waterline():SceneSnapshot.load(Path.of(args[0]));
        scene.camera[13]=(float)W/H;
        if(Boolean.getBoolean("flat")) scene.camera[18]=-1.f;
        // MNEE assumes a geometric plane. Keep optical waves, clear displacement on a private copy.
        if(scene.camera.length>32) scene.camera[32]=(int)scene.camera[32]&~(64|128);
        String program=System.getProperty("program","");
        if(!program.isEmpty()) {
            var pack=GraphicsProgram.compile("spectralgi 1\n"+program.replace(';','\n'));
            scene.camera=GraphicsProgram.embedded(scene.camera).overlay(pack).apply(scene.camera);
        }
        System.out.printf(Locale.ROOT,"camera %s medium %08x%n",Arrays.toString(Arrays.copyOf(scene.camera,20)),scene.cameraMedium);
        double[] a=new double[CELLS],b=new double[CELLS],sq=new double[CELLS];
        try {
            scene.uploadOffline();
            for(int k=FIRST;k<FIRST+RUNS;k++) {
                double[] x,y;
                if((k&1)==0) {x=render(scene,k,false); y=render(scene,k,true);}
                else {y=render(scene,k,true); x=render(scene,k,false);}
                for(int i=0;i<CELLS;i++) {
                    a[i]+=x[i]; b[i]+=y[i]; sq[i]+=(x[i]-y[i])*(x[i]-y[i]);
                }
            }
        } finally { NativeBridge.offlineClose(); }
        boolean reject=false;
        for(int i=0;i<CELLS;i++) {
            double delta=(b[i]-a[i])/RUNS;
            double se=Math.sqrt(Math.max(0,sq[i]/RUNS-delta*delta)/(RUNS-1));
            System.out.printf(Locale.ROOT,"%2d plain %.7f manifold %.7f delta %+.7f SE %.7f%n",i,a[i]/RUNS,b[i]/RUNS,delta,se);
            if(Math.abs(delta)>5*se+.002*Math.abs(a[i]/RUNS)+1e-6) reject=true;
        }
        if(Arrays.stream(sq).sum()==0) throw new AssertionError("no measurable manifold paths in this scene");
        if(reject) throw new AssertionError("regional disagreement");
        System.out.println("PASS manifold comparison");
    }
}
