import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Compare canonical public hits through a mixed section and an entirely instanced section. */
public final class PanelQueryTest {
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void face(ByteBuffer b, int m, float y, int x, int z, int rgba) {
        for (int k = 0; k < 4; ++k)
            b.putFloat(x+(k>=2?1:0)).putFloat(y).putFloat(z+(k==1||k==2?1:0))
                    .putFloat(.5f).putFloat(.5f).putInt(rgba);
        b.putInt(m);
    }
    static int material(int section,int index) {
        if (section==0) return 0x704;
        return switch (index) {
            case 0 -> 0x8200;
            case 1 -> 0x200;
            case 2 -> 0x204;
            default -> 0x704;
        };
    }

    public static void main(String[] args) {
        var scene = new SceneSnapshot();
        scene.camera[1]=2; scene.camera[4]=-1; scene.camera[6]=1; scene.camera[11]=-1;
        scene.camera[12]=.5f; scene.camera[13]=1.5f; scene.camera[15]=scene.camera[17]=1;
        scene.camera[18]=-1; scene.camera[23]=60; scene.camera[27]=1;
        scene.atlasW=scene.atlasH=1;
        scene.atlas=bytes(4).putInt(0,0xffcccccc);
        RayBatch rays=new RayBatch(4096);
        for (int section=0;section<2;++section) {
            var q=bytes((2048+section)*100);
            if (section==1) face(q,0,0,0,0,-1);
            for (int z=0;z<16;++z) for (int x=0;x<16;++x) for (int j=0;j<8;++j) {
                float y=.25f+j*.0625f;
                face(q,material(section,j),y,x,z,x%2==0?0xff4080ff:0xffff8040);
                rays.intersect(new Vec3(section*16+x+.31f,y+.02f,z+.42f),new Vec3(0,-1,0),531,0,RayBatch.LOOK);
            }
            scene.sections.add(new SceneSnapshot.Section(section,0,0,2048+section,q.flip()));
        }
        try (var r=RayScene.open(scene)) {
            r.trace(rays);
            for (int i=0;i<rays.size();++i) {
                var h=rays.get(i);
                if (h.event()!=RayBatch.Event.SURFACE || h.material()!=material(i/2048,i%8) ||
                        h.instance()!=i/2048 || h.quad()!=i%2048+i/2048 ||
                        Math.abs(h.position().y()-(.25+(i%8)*.0625))>1e-5 ||
                        !(i/8%2==0 ? h.albedo().x()>h.albedo().z()*2 : h.albedo().z()>h.albedo().x()*2))
                    throw new AssertionError("Wrong face or tint at "+i+" got "+h.event()+" "+h.instance()
                            +" "+h.quad()+" "+h.albedo()+" "+h.position());
            }
        }
        System.out.println("PASS 4096 panel hits with original section IDs, quad IDs and per-placement tint");
    }
}
