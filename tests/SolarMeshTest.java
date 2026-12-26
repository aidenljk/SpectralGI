import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.Environment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Launch twice with the same fresh frame counter, using the two proposals.
 * The sampled scene must be identical in both JVMs. See tools/qa/validate.py. */
public final class SolarMeshTest {
    static final int W=144,H=80,N=W*H;
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void face(ByteBuffer m,int x,int y,int z,int size,int word,boolean flip) {
        for(int i=0;i<4;i++) {
            int u=i<2?0:size,v=i==0||i==3?0:size;
            m.putFloat(x+(flip?v:u)).putFloat(y).putFloat(z+(flip?u:v))
                    .putFloat(.5f).putFloat(.5f).putInt(-1);
        }
        m.putInt(word);
    }
    static void tank() {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,memory(4).putInt(0,0xffbdbdbd));
        ByteBuffer m=memory(51300);
        for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
            face(m,x,4,z,1,3,false);
            face(m,x,4,z,1,3,true);
        }
        face(m,0,2,0,16,0,false);
        NativeBridge.section(0,0,0,m.flip(),513);
    }
    static void capture(int mesh,int frames,ByteBuffer data) {
        float[] c=new float[32];
        c[0]=c[2]=8; c[1]=3.6f; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.8f; c[13]=(float)W/H; c[14]=.6f; c[15]=.8f; c[17]=1;
        c[18]=25.37f; c[19]=1; c[23]=64; c[27]=1;
        c=Environment.from(c).waves(true,1.35f).waveSpectrum(true).wind(.21f,4)
                .waterGeometry(mesh).naturalWater(true).snapshot();
        var raw=memory(N*16);
        for(int frame=0;frame<frames;++frame) {
            NativeBridge.renderAt(0,W,H,c,NativeBridge.SPECTRAL_WALK|5,4,0,3);
            NativeBridge.readLinear(raw);
            for(int i=0;i<N;i++) {
                float y=raw.getFloat(16*i+4);
                if(!Float.isFinite(y)) throw new AssertionError("nonfinite solar estimate");
                data.putFloat(y);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        String guide=System.getenv("SPECTRALGI_WATER_GUIDE");
        if(args.length!=1 || !("2".equals(guide) || "5".equals(guide)) ||
                !"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalArgumentException("Use tools/qa/validate.py gpu --only SolarMeshTest");
        int frames=48;
        Path reference=Path.of(args[0]);
        var data=ByteBuffer.allocate((frames+1)*N*4);
        NativeBridge.load();
        try {
            tank();
            capture(0,1,data);
            capture(1,frames,data);
        } finally { NativeBridge.close(); }
        if(guide.equals("2")) {
            Files.write(reference,data.array(),java.nio.file.StandardOpenOption.CREATE_NEW);
            return;
        }
        var a=ByteBuffer.wrap(Files.readAllBytes(reference)).asFloatBuffer();
        var b=data.flip().asFloatBuffer();
        if(a.limit()!=b.limit()) throw new AssertionError("mismatched sample count");
        double old=0,now=0;
        int different=0;
        for(int i=0;i<a.limit();++i) {
            float x=a.get(i),y=b.get(i);
            if(i<N) {
                if(x!=y) throw new AssertionError("flat control changed at pixel "+i);
            } else {
                if(Math.abs(x-y)>1e-6) different++;
                old+=x;
                now+=y;
            }
        }
        System.out.printf(Locale.ROOT,"mesh %d / %d changed, energy %.8f vs %.8f, ratio %.6f%n",
                different,N*frames,old/(N*frames),now/(N*frames),now/old);
        if(different<N || !(old>N && Math.abs(now/old-1)<.04))
            throw new AssertionError("missing displaced proposal or incompatible transport");
        System.out.println("PASS live solar mesh path and flat control");
    }
}
