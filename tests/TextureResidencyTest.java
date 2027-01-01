package dev.spectralgi;

import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayBatch.Vec3;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Full ray queries, not just host copies. The harness forces residency on
 * this small atlas. Run again without it to exercise the dense fallback. */
public final class TextureResidencyTest {
    static final int W=2048, ROWS=1024, H=ROWS+3;
    static final Vec3 DOWN=new Vec3(0,-1,0);
    static int tested;
    static ByteBuffer memory(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static int mix(int i) {
        int z=(i+13)*0x47d68c27;
        z^=z>>>13;
        z*=0x40c27fc7;
        return z^(z>>>16);
    }

    static SceneSnapshot data() {
        var s=new SceneSnapshot();
        s.camera[1]=2; s.camera[4]=-1; s.camera[6]=1; s.camera[11]=-1;
        s.camera[12]=.5f; s.camera[13]=1; s.camera[15]=s.camera[17]=1;
        s.camera[18]=-1; s.camera[23]=40; s.camera[27]=1;
        s.atlasW=s.pbrW=W; s.atlasH=s.pbrH=H; s.atlasUvRows=ROWS;
        s.atlas=memory(4*W*H); s.spec=memory(4*W*H); s.normal=memory(4*W*H);
        for (int i=0;i<W*H;++i) {
            int m=mix(i);
            s.atlas.putInt(4*i,0xff404040|(m&0x003f3f3f));
            s.spec.putInt(4*i,m&0xbfbf);
            // Use material AO as an independent, measurable normal-map channel.
            s.normal.putInt(4*i,0xff808080|((m>>>3)&0x007f0000));
        }
        return s;
    }

    static void change(int x,int y,int w,int h,int section) {
        var q=memory(100);
        for (int k=0;k<4;++k) {
            float u=k>=2?1:0,v=k==1||k==2?1:0;
            q.putFloat(u).putFloat(.5f).putFloat(v)
             .putFloat((x+u*w)/W).putFloat((y+v*h)/ROWS).putInt(-1);
        }
        NativeBridge.offlineSection(section,0,0,q.flip(),1);
    }

    static double linear(int x) {
        double u=(x&255)/255.;
        return u<=.04045 ? u/12.92 : Math.pow((u+.055)/1.055,2.4);
    }
    static void eq(float a,double b,int x,int y,String channel) {
        if (!(Math.abs(a-b)<.00002))
            throw new AssertionError(channel+" at "+x+","+y+" got "+a+" expected "+b);
    }
    static void check(SceneSnapshot s,int x,int y,int w,int h) {
        var settings=OfflineSettings.photo();
        settings.adaptive=false;
        try (var scene=NativeBridge.offlineRayFrame(16,16,settings.toNative(0),s.camera,null,0,0)) {
            var rays=new RayBatch(w*h);
            for (int j=0;j<h;++j) for (int i=0;i<w;++i)
                rays.intersect(new Vec3((i+.35f)/w,2,(j+.65f)/h),DOWN,531,0,RayBatch.LOOK);
            scene.trace(rays);
            for (int i=0;i<rays.size();++i) {
                var hit=rays.get(i);
                int u=x+i%w,v=y+i/w,at=4*(u+W*v);
                if (hit.event()!=RayBatch.Event.SURFACE) throw new AssertionError("Missed quad "+u+","+v);
                int a=s.atlas.getInt(at),sp=s.spec.getInt(at);
                double ao=(s.normal.get(at+2)&255)/255.,rough=1-(sp&255)/255.;
                eq(hit.albedo().x(),ao*linear(a),u,v,"R");
                eq(hit.albedo().y(),ao*linear(a>>>8),u,v,"G");
                eq(hit.albedo().z(),ao*linear(a>>>16),u,v,"B");
                eq(hit.alpha(),rough*rough,u,v,"roughness");
                eq(hit.f0().x(),(sp>>>8&255)/255.,u,v,"F0");
                ++tested;
            }
        }
    }
    public static void main(String[] args) {
        var s=data();
        NativeBridge.loadOffline();
        try {
            s.uploadOffline();
            change(120,38,161,98,0); check(s,120,38,161,98);
            // Grow beyond the first allocation and then release that section.
            change(960,0,1088,832,1); check(s,120,38,161,98);
            NativeBridge.offlineSection(1,0,0,null,0);
            change(W-179,H-17,179,17,0); check(s,W-179,H-17,179,17);
            // Cross several page boundaries and the short final row.
            var patch=memory(W*3*4);
            for (int i=0;i<W*3;++i) {
                int c=0xff4573ae+(i%23);
                patch.putInt(4*i,c);
                s.atlas.putInt(4*(W*ROWS+i),c);
            }
            NativeBridge.offlineAtlasRegion(0,ROWS,W,3,patch);
            check(s,W-179,H-17,179,17);
            change(483,ROWS,190,3,0); check(s,483,ROWS,190,3);
            // A flat, interned specular plane is cheaper than duplicating
            // it in the resident working set. The normal plane stays unique.
            for (int i=0;i<W*H;i++) s.spec.putInt(4*i,0x1073);
            NativeBridge.offlinePbr(W,H,s.spec,s.normal);
            check(s,483,ROWS,190,3);
            // Same dimensions, new image, unchanged acceleration structure.
            for (int i=0;i<W*H;i++) s.atlas.putInt(4*i,0xff377b95);
            NativeBridge.offlineAtlas(W,H,s.atlas);
            check(s,483,ROWS,190,3);
            // If most pages are needed, resolve the complete image.
            change(0,0,W,ROWS,1); check(s,483,ROWS,190,3);
        } finally { NativeBridge.offlineClose(); }
        System.out.println("PASS "+tested+" visible texels across growth, patch, PBR replacement and fallback");
    }
}
