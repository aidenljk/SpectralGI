import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import static dev.spectralgi.api.RayBatch.*;

/** Small steps below a sky opening. Check actual sampled hit parameters before testing radiance. */
public final class RainFilmTest {
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void face(ByteBuffer q,int x,float y,int z,int material) {
        for(int k=0;k<4;k++) {
            int i=material==0?k:3-k;
            q.putFloat(x+(i<2?0:1)).putFloat(y).putFloat(z+(i==0||i==3?0:1))
                    .putFloat(.25f).putFloat(.75f).putInt(-1);
        }
        q.putInt(material);
    }
    static SceneSnapshot create(String expression,float wetness) {
        var scene=new SceneSnapshot();
        float[] c=scene.camera;
        c[0]=4.5f; c[1]=3; c[2]=4.5f; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.21f; c[13]=1; c[15]=1; c[18]=21; c[23]=64; c[27]=1;
        c=Environment.from(c).wetSurfaces(true).weather(1,0,0,wetness).snapshot();
        scene.camera=expression.isEmpty()?c:GraphicsProgram.compile(
                "spectralgi 1\ntag=7\nrain_film="+expression).apply(c);
        scene.atlasW=scene.atlasH=scene.atlasUvRows=1;
        scene.atlas=bytes(4).putInt(0,0xffbccbd1);
        var q=bytes(83*100);
        for(int x=0;x<9;x++) for(int z=0;z<9;z++)
            face(q,x,x==4 && z==4?1:1.5f,z,0);
        face(q,7,5,4,0); // Roof above the right-hand probe.
        face(q,2,6,4,5|(12<<8));
        scene.sections.add(new SceneSnapshot.Section(0,0,0,83,q.flip()));
        return scene;
    }
    static int[] probe(String program,float strength) {
        try(var scene=RayScene.open(create(program,strength))) {
            var rays=new RayBatch(4);
            for(int x:new int[]{4,5,6,7})
                rays.intersect(new Vec3(x+.5f,3,4.5f),new Vec3(0,-1,0),550,0,LOOK);
            scene.trace(rays);
            int[] film=new int[4];
            for(int i=0;i<4;i++) {
                var a=rays.get(i);
                if(a.event()!=Event.SURFACE || !a.front() || (!program.isEmpty() && a.tag()!=7))
                    throw new AssertionError("Paving tag "+a.event()+" "+a.front()+" "+a.tag());
                film[i]=a.coat();
            }
            return film;
        }
    }
    static void inspect() {
        int[] q=probe("vec3(0,source.x/4,0)",1);
        System.out.printf(Locale.ROOT,"Coat from basin to shelter %d %d %d %d%n",q[0],q[1],q[2],q[3]);
        if(!(q[0]>150 && q[1]<q[2] && q[2]<=64 && q[3]==0)) throw new AssertionError("Terraces");
        if(probe("vec3(0,source.z*step(6,tag)*uv.y,0)",.5f)[0]!=96) throw new AssertionError("Inputs");
        if(probe("vec3(0,2,0)",1)[0]!=255 || probe("vec3(0,-1,0)",1)[0]!=0) throw new AssertionError("Bounds");
        if(probe("1",0)[0]!=0 || probe("1",1)[3]!=0) throw new AssertionError("Rain gates");
        if(!java.util.Arrays.equals(probe("",.63f),probe("value",.63f))) throw new AssertionError("Identity");
    }
    public static void main(String[] args) throws Exception {
        inspect();
        // Reuse the window test's four-device film reader.
        NativeBridge.load();
        try {
            double ref=0;
            for(int mode:new int[]{0,-2,-1,-3}) {
                double wet=PaneRainTest.render(create("value",.65f),mode);
                double off=PaneRainTest.render(create("0",.65f),mode);
                double ratio=wet/off;
                System.out.printf(Locale.ROOT,"mode %d wet %.7f bare %.7f ratio %.6f%n",mode,wet,off,ratio);
                if(!(Math.abs(ratio-1)>.01)) throw new AssertionError("Unchanged material");
                if(mode==0) ref=ratio;
                if(mode==-2 && Math.abs(ratio/ref-1)>.02) throw new AssertionError("Host rain map");
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
        System.out.println("PASS stored film, shelter and packing in the live and offline walks");
    }
}
