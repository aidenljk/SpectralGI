package dev.spectralgi;

import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** The very same GAS must follow a changed alpha mask on a recorded sprite. */
public final class PanelOpacityTest {
    static final int SIZE=128;
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static boolean visible(int x,int y) {
        int dx=x-62,dy=y-69;
        return (dx*dx+dy*dy < 49*49 && x>y/3+9) || x>=98;
    }
    static void paint(ByteBuffer image,boolean inverted) {
        for(int y=0;y<SIZE;++y) for(int x=0;x<SIZE;++x)
            image.putInt(4*(y*SIZE+x),0x88cc88 | ((visible(x,y)^inverted)?96:95)<<24);
    }
    static void trace(SceneSnapshot s,int cell,boolean inverted) {
        var settings=OfflineSettings.photo();
        settings.adaptive=false;
        try (var scene=NativeBridge.offlineRayFrame(16,16,settings.toNative(0),s.camera,null,0,0)) {
            var rays=new RayBatch(SIZE*SIZE);
            for(int y=0;y<SIZE;++y) for(int x=0;x<SIZE;++x)
                rays.intersect(new Vec3(cell+(x+.4f)/SIZE,2,(y+.6f)/SIZE),new Vec3(0,-1,0),559,3,RayBatch.LOOK);
            scene.trace(rays);
            for(int i=0;i<rays.size();++i) {
                int x=i%SIZE,y=i/SIZE;
                var hit=rays.get(i);
                int a=cell<8?x:SIZE-1-x, b=SIZE-1-a;
                // The two meshes use identical sets of masks in opposite
                // orders. Check the first visible sheet and its original ID.
                int top=(visible(a,y)^inverted)?7:(visible(b,y)^inverted)?6:cell>=12?0:-1;
                if (top>=0 ? hit.event()!=RayBatch.Event.SURFACE || hit.quad()!=8*cell+top : hit.event()!=RayBatch.Event.MISS)
                    throw new AssertionError("Wrong coverage at "+x+","+y+", changed="+inverted+" got "
                            +hit.event()+" quad "+hit.quad());
            }
        }
    }
    public static void main(String[] args) {
        var s=new SceneSnapshot();
        s.camera[1]=2; s.camera[4]=-1; s.camera[6]=1; s.camera[11]=-1;
        s.camera[12]=.5f; s.camera[13]=1; s.camera[15]=s.camera[17]=1; s.camera[18]=-1;
        s.camera[23]=40; s.camera[27]=1;
        // Offline rectangle updates are deliberately limited to the append area.
        // Exercise the nontrivial v scale and an actual permitted patch there.
        s.atlasW=s.atlasUvRows=SIZE; s.atlasH=5*SIZE; s.atlas=bytes(20*SIZE*SIZE);
        var tile=s.atlas.slice(4*SIZE*SIZE,4*SIZE*SIZE).order(ByteOrder.nativeOrder());
        // Leave identical transparent gutters around each copy. Conservative
        // microtriangle bounds extend beyond the edge of a sprite.
        var twin=s.atlas.slice(12*SIZE*SIZE,4*SIZE*SIZE).order(ByteOrder.nativeOrder());
        paint(tile,false);
        paint(twin,false);
        var q=bytes(128*100);
        for(int x=0;x<16;++x) for(int f=0;f<8;++f) {
            for(int i=0;i<4;++i) {
                float u=i>=2?1:0,v=i==1||i==2?1:0;
                boolean flip=(x>=8)^(f%2==0);
                q.putFloat(x+u).putFloat(.25f+f*.0625f).putFloat(v)
                        .putFloat(flip?1-u:u).putFloat((x>=8?3:1)+v).putInt(-1);
            }
            // The last four placements carry an always-solid support.
            // No opacity micromap or atlas patch may punch through it.
            q.putInt(x>=12 && f==0 ? 0x8200 : f==0 ? 0x8704 : 0x704);
        }
        s.sections.add(new SceneSnapshot.Section(0,0,0,128,q.flip()));
        NativeBridge.loadOffline();
        try {
            s.uploadOffline();
            trace(s,3,false);
            trace(s,11,false);
            trace(s,13,false);
            paint(tile,true);
            NativeBridge.offlineAtlasRegion(0,SIZE,SIZE,SIZE,tile);
            trace(s,3,true);
            trace(s,11,false);
            paint(tile,false);
            NativeBridge.offlineAtlasRegion(0,SIZE,SIZE,SIZE,tile);
            trace(s,3,false);
            trace(s,11,false);
            paint(twin,true);
            NativeBridge.offlineAtlasRegion(0,3*SIZE,SIZE,SIZE,twin);
            trace(s,3,false);
            trace(s,11,true);
            trace(s,13,true);
        } finally { NativeBridge.offlineClose(); }
        System.out.println("PASS 163840 opacity tests with reordered masks, solid supports and independent atlas patches");
    }
}
