package dev.spectralgi;

import dev.spectralgi.api.CameraTrack;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** End-to-end recording replay on the live acceleration structure. */
public final class RecordingReplayTest {
    static final int SIDE=48,COUNT=SIDE*SIDE;
    static final int LIGHT=5|(1<<18)|(3<<19);
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void check(boolean ok,String msg) { if(!ok) throw new AssertionError(msg); }

    static void plane(ByteBuffer b,int y,boolean up,int material,int tint) {
        for(int i=0;i<4;i++) {
            int k=up?i:3-i;
            b.putFloat(k<2?0:16).putFloat(y).putFloat(k==0||k==3?0:16);
            b.putFloat(.5f).putFloat(.5f).putInt(tint);
        }
        b.putInt(material);
    }
    static SceneSnapshot.Section entity(int y,int tint) {
        ByteBuffer b=bytes(100);
        if(y>0) plane(b,y,true,LIGHT,tint);
        return new SceneSnapshot.Section(0,SceneSnapshot.ENTITY_KEY_Y,0,y>0?1:0,b.flip());
    }
    static SceneSnapshot lake() {
        var s=new SceneSnapshot();
        s.width=s.height=SIDE;
        float[] c=s.camera;
        c[0]=8; c[1]=12; c[2]=8;
        c[4]=-1; c[6]=1; c[11]=-1; c[12]=.3f;
        c[13]=1; c[15]=1; c[18]=-1; c[23]=256; c[27]=1;
        s.atlasW=s.atlasH=1;
        s.atlas=bytes(4).putInt(0,-1);
        ByteBuffer b=bytes(300);
        plane(b,1,false,3,-1);
        plane(b,4,true,3,-1);
        plane(b,5,true,LIGHT,0xff0000ff);
        s.sections.add(new SceneSnapshot.Section(0,0,0,3,b.flip()));
        s.sections.add(entity(7,0xff00ff00));
        return s;
    }
    static void checkFrame(float[] camera,ReplayGeometry geometry,int expected,int hot,int cold) {
        var image=bytes(COUNT*16);
        var frame=bytes(COUNT*8);
        for(int k=0;k<2;k++) {
            NativeBridge.render(0,SIDE,SIDE,camera,4,3,0);
            geometry.settle();
            NativeBridge.readLinear(image.clear());
            NativeBridge.readbackFrame(frame.clear());
            int i=COUNT/2+SIDE/2;
            float a=image.getFloat(i*16+4*hot),b=image.getFloat(i*16+4*cold);
            float depth=frame.getFloat(4*(COUNT+i));
            check(a>2.99f && b<1.e-5f,"visibility "+a+"/"+b);
            check(Math.abs(depth-expected)<.004f,"depth "+depth+" expected "+expected);
        }
    }
    static void probe(float[] camera,int expected) {
        var c = camera.clone();
        c[19] = expected == 3 ? 0 : 1; // stale recorded bit from the other side
        NativeBridge.renderAt(0,SIDE,SIDE,c,4,3,0,NativeBridge.PROBE_CAMERA);
        check(NativeBridge.frameMedium(false)==expected,"stale live medium");
        check(c[19]==(expected==3?0:1),"changed caller camera");
    }

    static void offline(SceneSnapshot scene) {
        scene.uploadOffline();
        var s = OfflineSettings.photo();
        s.adaptive = false;
        float[] c = scene.camera.clone();
        for (int y : new int[]{2,12,2}) {
            c[1] = y;
            c[19] = y>4 ? 1 : 0;
            int medium = y>4 ? 0 : 3;
            var settings = s.toNative(NativeBridge.PROBE_CAMERA);
            NativeBridge.offlineBegin(SIDE,SIDE,settings,c,null,true);
            check(NativeBridge.frameMedium(true)==medium,"stale offline medium");
            try (var view = NativeBridge.offlineRayFrame(1,1,settings,c,null,0,0)) {
                check(view.cameraMedium()==medium && view.probeEyeMedium()==medium &&
                        view.camera()[19]==1-c[19],"wrong provider medium");
            }
        }
        c[19] = 1;
        NativeBridge.offlineBegin(SIDE,SIDE,s.toNative(0),c,null,true);
        check(NativeBridge.frameMedium(true)==3,"lost legacy underwater bit");
        try (var ice = NativeBridge.offlineRayFrame(1,1,s.toNative(6),c,null,0,0)) {
            check(ice.cameraMedium()==6 && ice.camera()[19]==0,"explicit ice medium");
        }
    }

    public static void main(String[] args) throws Exception {
        Path parent=Files.createTempDirectory(Path.of("."),"live-shot-");
        Path dir=parent.resolve("shot");
        var s=lake();
        try(var out=RecordingWriter.create(dir,s)) {
            out.frame(0,s.camera,0,0,1);
            out.frame(1,s.camera,0,0,1,List.of(entity(8,0xff00ff00)));
            float[] shifted=s.camera.clone();
            shifted[0]-=128;
            out.frame(2,shifted,128,0,1,List.of(entity(9,0xff00ff00)));
            out.frame(3,shifted,128,0,1,List.of(entity(0,0)));
            out.finish();
        }
        NativeBridge.load();
        try {
            var base=SceneSnapshot.load(dir.resolve("base.sgscene"));
            base.uploadRealtime();
            check(NativeBridge.liveMediumAt(8,2,8)==3,"water not found");
            check(NativeBridge.liveMediumAt(8,12,8)==0,"false inside");
            var geometry=new ReplayGeometry();
            try(var shot=new ShotPlayback(dir,base,SceneEdits.CameraEdit.IDENTITY,dir.resolve("track.txt"),dir.resolve("weather.txt"))) {
                check(shot.length(30,20)==91,"length should be controlled by captured frames");
                for(int i=0;i<=3;i++) {
                    var v=shot.advance(i,1,false,geometry);
                    NativeBridge.origin(v.originX(),v.originZ());
                    geometry.advance();
                    var c=v.camera();
                    int medium=NativeBridge.liveMediumAt(c[0],c[1],c[2]);
                    check(shot.medium(c,medium)==0,"wrong exterior medium");
                    checkFrame(c,geometry,i==3?7:5-i,i==3?0:1,i==3?1:0);
                }
            }
            // First frame of a seek must apply every change at or before
            // the requested time and the pose in the new floating origin.
            Path pose=dir.resolve("track.txt");
            var move=CameraTrack.parse("curve linear\n0 8 12 8 270 90 40\n2 8 2 8 270 -45 60\n3 8 12 8 270 90 40");
            Files.writeString(pose,move.source());
            base.uploadRealtime();
            geometry=new ReplayGeometry();
            try(var shot=new ShotPlayback(dir,base,SceneEdits.CameraEdit.IDENTITY,pose,dir.resolve("weather.txt"))) {
                var v=shot.advance(2,1.6f,false,geometry);
                NativeBridge.origin(v.originX(),v.originZ());
                geometry.advance();
                var c=v.camera();
                check(c[0]==-120 && c[13]==1.6f,"rebased pose");
                check(shot.probeInFrame(),"free camera needs an in-frame probe");
                probe(c,3);
                check(shot.medium(c,NativeBridge.liveMediumAt(c[0],c[1],c[2]))==3 && c[19]==1,"dive medium");
                v=shot.advance(3,1,false,geometry);
                NativeBridge.origin(v.originX(),v.originZ());
                geometry.advance();
                c=v.camera();
                check(shot.medium(c,NativeBridge.liveMediumAt(c[0],c[1],c[2]))==0 && c[19]==0,"surface medium");
                probe(c,0);
                checkFrame(c,geometry,7,0,1);
            }
            offline(base);
        } finally { NativeBridge.close(); }
        for (String name:List.of("base.sgscene","frames.bin.gz","track.txt")) Files.delete(dir.resolve(name));
        Files.delete(dir);
        Files.delete(parent);
        System.out.println("PASS recorded entities, live mesh edits, freeze, removal, pose, seek, medium and rebase");
    }
}
