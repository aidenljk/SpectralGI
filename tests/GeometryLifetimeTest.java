import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.RayScene;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static dev.spectralgi.api.RayBatch.LOOK;

/** Exercise delayed GAS size reports. A key can name several builds before
 * the first scene is assembled, including across a dimension reset. */
public final class GeometryLifetimeTest {
    static final int X=65536,Z=-65536;
    static ByteBuffer buffer(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }

    static void floor(ByteBuffer b,int y,boolean top,int material,int color) {
        for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
            for(int i=0;i<4;i++) {
                int k=top?i:3-i;
                b.putFloat(x+(k<2?0:1)).putFloat(y).putFloat(z+(k==0||k==3?0:1))
                        .putFloat(.5f).putFloat(.5f).putInt(color);
            }
            b.putInt(material);
        }
    }

    static float[] camera() {
        float[] c=new float[32];
        c[0]=8; c[1]=12; c[2]=8; c[4]=-1; c[6]=1; c[11]=-1;
        c[12]=.25f; c[13]=1; c[15]=1; c[18]=-1; c[23]=1024; c[27]=1;
        return c;
    }

    static void queries() {
        var s=new SceneSnapshot();
        s.camera=camera();
        s.originX=16.*X; s.originZ=16.*Z;
        s.atlasW=s.atlasH=s.atlasUvRows=1;
        s.atlas=buffer(4).putInt(0,-1);
        final int columns=13, rows=9;
        var old=buffer(25600);
        floor(old,9,true,8,0xff0000ff);
        old.flip();
        var b=new RayBatch(columns*rows*256);
        Vec3 down=new Vec3(0,-1,0);
        for(int z=0;z<rows;z++) for(int x=0;x<columns;x++) {
            var next=buffer(25600);
            floor(next,1+(x+z)%6,true,8,0xff00ff00);
            s.sections.add(new SceneSnapshot.Section(X+x,0,Z+z,256,old));
            s.sections.add(new SceneSnapshot.Section(X+x,0,Z+z,256,next.flip()));
            for(int i=0;i<256;i++) {
                float u=16*x+i%16+.25f,v=16*z+i/16+.625f;
                b.intersect(new Vec3(u,14,v),down,550,0,LOOK);
            }
        }
        try(var rays=RayScene.open(s)) {
            rays.trace(b);
            for(int i=0;i<b.size();i++) {
                var hit=b.get(i);
                int x=(i/256)%columns,z=i/(256*columns);
                if(hit.kind()!=8 || hit.quad()!=i%256 || !hit.front() || hit.albedo().y()<.9999 ||
                        Math.abs(hit.distance()-(13-(x+z)%6))>1e-5)
                    throw new AssertionError("Stale section or primitive "+i+" "+hit.distance()+" "+hit.quad());
            }
        }
        System.out.println(b.size()+" primary rays reached the replacement quads");
    }

    static void remove() {
        var slab=buffer(51200);
        floor(slab,1,false,3,-1);
        floor(slab,2,true,3,-1);
        slab.flip();
        var ice=buffer(51200);
        floor(ice,3,false,6,-1);
        floor(ice,4,true,6,-1);
        ice.flip();
        for(int n=0;n<3;n++) {
            NativeBridge.offlineReset();
            NativeBridge.offlineOrigin(X*16.,Z*16.);
            NativeBridge.offlineAtlas(1,1,buffer(4).putInt(0,-1));
            for(int i=0;i<21;i++) {
                NativeBridge.offlineSection(X,0,Z,slab,512);
                NativeBridge.offlineSection(X,0,Z,null,0);
            }
            NativeBridge.offlineSection(X,0,Z,ice,512);
            if(n==0) continue;
            if(NativeBridge.offlineMediumAt(8,3.5f,8)!=6 || NativeBridge.offlineMediumAt(8,1.5f,8)!=0)
                throw new AssertionError("Stale medium after unload");
        }
    }

    static void frames() {
        final int side=48;
        var c=camera();
        var p=buffer(side*side*16);
        NativeBridge.reset();
        NativeBridge.origin(16.*X,16.*Z);
        NativeBridge.atlas(1,1,buffer(4).putInt(0,-1));
        for(int i=0;i<12;i++) {
            if(i==6) {
                NativeBridge.reset();
                NativeBridge.origin(16.*X,16.*Z);
            }
            boolean green=(i&1)==1;
            var q=buffer(25600);
            floor(q,i%5,true,5|(1<<18)|(3<<19),green?0xff00ff00:0xff0000ff);
            NativeBridge.remove(X,0,Z);
            NativeBridge.section(X,0,Z,q.flip(),256);
            for(int k=0;k<3;k++) {
                NativeBridge.render(0,side,side,c,4,3,0);
                NativeBridge.readLinear(p);
                int at=16*(side*side/2+side/2);
                float hot=p.getFloat(at+(green?4:0)), cold=p.getFloat(at+(green?0:4));
                if(!(hot>2.99f && cold<1e-5f))
                    throw new AssertionError("Live edit "+i+" frame "+k+" "+hot+"/"+cold);
            }
        }
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            queries();
            remove();
            NativeBridge.offlineClose();
            frames();
            System.out.println("PASS geometry replacement, primitive IDs, removal, reset, rebase and live edits");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
