package dev.spectralgi;

import dev.spectralgi.api.BubbleField;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.HeightFog;
import dev.spectralgi.api.HullTrack;
import dev.spectralgi.api.SnowCoating;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

/** High-rate replay of a low-rate moving origin, plus discontinuous edits. */
public final class FrameMotionTest {
    static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static void near(double actual, double expected) {
        check(Math.abs(actual-expected) < 1e-4, actual + " != " + expected);
    }

    static SceneSnapshot.Section entity(int x, float position, int uv, int material) {
        var data = ByteBuffer.allocateDirect(100).order(ByteOrder.nativeOrder());
        for (int i=0; i<4; i++) {
            data.putFloat(position-16*x).putFloat(63).putFloat(i);
            data.putInt(uv).putInt(0).putInt(0x12345678);
        }
        data.putInt(material).flip();
        return new SceneSnapshot.Section(x,8192,0,1,data);
    }

    private static final class Sink implements Consumer<SceneSnapshot.Section> {
        float x;
        int terrain, changes, deleted;
        @Override public void accept(SceneSnapshot.Section s) {
            if (s.y() != 8192) { terrain++; return; }
            if (s.count() == 0) { deleted++; return; }
            check(s.quads().isDirect(), "upload needs a direct buffer");
            check(s.quads().getInt(20)==0x12345678, "packed color");
            x = 16*s.x()+s.quads().getFloat(0);
            changes++;
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."),"moving-").resolve("shot");
        var base = new SceneSnapshot();
        base.width = 128;
        base.height = 72;
        base.atlasW = base.atlasH = 4;
        base.atlas = ByteBuffer.allocateDirect(64);
        var a = new float[128];
        a[5] = a[10] = a[15] = 1;
        a[6] = -1;
        a[12] = .7f;
        a[18] = 86399.75f;
        a = Environment.from(a).precipitation(true,1).cloudDisplacement(30_000_000.75,2)
                .hull(new HullTrack(63,0,.1f,1,-.5f,2,0,2))
                .heightFog(new HeightFog(.01f, 62, 3, .2f))
                .fogVolumes(List.of(new FogVolume(3,65,6,4,1,2,.02f), new FogVolume(0,1,2,3,4,5,0)))
                .bubbles(new BubbleField(1,0,List.of(new FogVolume(4,62,2,3,1,2,.2f))))
                .snowCoating(new SnowCoating(.5f,100)).impact(2,63,3,0,.3f).snapshot();
        base.camera = a.clone();
        var b = Environment.from(a).translateEvents(-256,256).cloudDisplacement(30_000_002.75,1)
                .bubbles(new BubbleField(3,1,List.of(new FogVolume(-250,61,256,2,1,2,1))))
                .snowCoating(new SnowCoating(1,200))
                .heightFog(new HeightFog(.03f, 64, 5, .6f))
                .fogVolumes(List.of(new FogVolume(-249,67,258,2,2,3,.12f),new FogVolume(900,1,2,3,4,5,1)))
                .hull(new HullTrack(63,0,.1f,1,-254.5f,258,-254,258)).snapshot();
        b[0] = -254; b[2] = 256; b[18] = .25f; b[67] = .5f;
        b[3] = .6f; b[5] = .8f; b[6] = -.8f; b[8] = .6f;
        b[19] = 1;
        var cut = Environment.from(b).snowCoating(null).bubbles(null).snapshot();
        cut[19] = 0;
        cut[0] += 200;
        var terrain = new SceneSnapshot.Section(0,3,0,1,ByteBuffer.allocate(100));
        var gone = new SceneSnapshot.Section(0,8192,0,0,ByteBuffer.allocate(0));
        try (var w = RecordingWriter.create(dir,base)) {
            w.frame(0,a,100,-100,1,List.of(entity(0,15,0,1)));
            w.frame(.5f,b,356,-356,2,List.of(terrain,gone,entity(1,17,0,1)));
            w.frame(1,cut,356,-356,1,List.of(entity(1,19,1,1)));
            w.frame(1.5f,cut,356,-356,1,List.of(entity(1,21,1,2)));
            w.frame(2,cut,356,-356,1,List.of(entity(1,73,1,2)));
            w.frame(2.5f,cut,356,-356,1,List.of(terrain,terrain));
            w.frame(3.3f,cut,356,-356,1,List.of(entity(1,75,1,2)));
            w.frame(11.9f,cut,356,-356,1,List.of(entity(1,77,1,2)));
            w.finish();
        }
        var sink = new Sink();
        Path missing = dir.resolve("offline.txt");
        try (var shot = new ShotPlayback(dir,base,SceneEdits.CameraEdit.IDENTITY,missing,missing)) {
            check(shot.length(120,0) == 1429,"float timestamp lost final frame");
            shot.interpolate();
            for (int i=0; i<8; ++i) {
                var view = shot.advance(i/16.,2,true,sink);
                check(shot.probeInFrame() == (i != 0),"water crossing at " + i);
                float[] c = view.camera();
                near(view.originX()+c[0],100+i*.25);
                near(view.originZ()+c[2],-100);
                near(c[3]*c[3]+c[5]*c[5],1);
                near(c[3]*c[6]+c[5]*c[8],0);
                near(c[13],2);
                near(c[18],(86399.75+i/16.)%86400.);
                var stratum = shot.exposure(c,i/16.,i/16.+.002);
                near(stratum.duration(),.002);
                near(stratum.residual(),0);
                near(c[67],i/16.);
                near(view.exposure(),1+i/8.);
                var env = Environment.from(c);
                near(env.hull().positions()[2],i*.25);
                near(env.snowCoating().waterEquivalent(),.5+i/16.);
                near(env.snowCoating().radiusMicrons(),100+i*12.5);
                near(env.heightFog().extinction(),.01+i*.0025);
                near(env.heightFog().baseY(),62+i*.25);
                near(env.bubbles().falls(),1+i*.25);
                near(env.bubbles().wake(),i*.125);
                var air=env.bubbles().volumes().getFirst();
                near(air.x(),4+i*.25);
                near(air.z(),2-i*.25);
                near(air.y(),62-i*.125);
                near(air.extinction(),.2+i*.1);
                var puff=env.fogVolumes().getFirst();
                near(puff.x(),3+i*.5);
                near(puff.y(),65+i*.25);
                near(puff.z(),6-i*.5);
                near(puff.radiusX(),4-i*.25);
                near(puff.extinction(),.02+i*.0125);
                near(env.fogVolumes().getLast().x(),0);
                near(env.cloudDisplacementX(),30_000_000.75+i*.25);
                near(sink.x,15+i*.25);
                check(sink.deleted == 0 && sink.terrain == 0,"future payload leaked");
            }
            var key = shot.advance(.5,1,true,sink);
            near(key.originX(),356);
            near(shot.exposure(key.camera(),.49,.51).duration(),0);
            check(!shot.probeInFrame() && key.camera()[19]==1,"exact recorded water key");
            check(sink.terrain == 1 && sink.deleted == 1,"key boundary");
            near(sink.x,17);
            int changes = sink.changes;
            var v = shot.advance(.75,1,true,sink);
            near(v.camera()[0], -254);
            var partial = Environment.from(v.camera()).bubbles();
            near(partial.falls(),1.5);
            near(partial.wake(),.5);
            check(partial.volumes().size() == 1,"authored cloud cut");
            near(Environment.from(v.camera()).snowCoating().waterEquivalent(),.5);
            near(Environment.from(v.camera()).snowCoating().radiusMicrons(),200);
            check(!shot.probeInFrame(),"probed a discontinuous cut");
            check(sink.changes == changes,"UV mismatch");
            shot.advance(1.25,1,true,sink);
            near(sink.x,19);
            shot.advance(1.75,1,true,sink);
            near(sink.x,21);
            shot.advance(2.25,1,true,sink);
            near(sink.x,73);
            shot.advance(2.5,1,true,sink);
            check(sink.terrain == 2,"coalescing");
            int uploads = sink.changes;
            shot.advance(3.3,1,true,sink);
            check(sink.changes == uploads+1,"interpolated an exact float-time key twice");
            try { shot.advance(0,1,true,sink); throw new AssertionError("rewind"); }
            catch (IllegalArgumentException expected) { }
        }
        try (var shot = new ShotPlayback(dir,base,SceneEdits.CameraEdit.IDENTITY,missing,missing)) {
            shot.interpolate();
            var early = shot.advance(.001,1,true,s -> {});
            var t = shot.exposure(early.camera(),0,.002);
            near(t.duration(),.002);
            near(t.residual(),.001);
            var packed = t.apply(new float[27]);
            check(packed.length == 36 && packed[28] == 0, "pinhole changed");
            near(packed[34],.002);
            near(packed[35],.001);
        }
        var path = dir.resolve("wind-test.txt");
        Files.writeString(path,"0 0 2 0\n1 2 2 0\n3 2 2 0\n4 602 2 0");
        try (var shot = new ShotPlayback(dir,base,SceneEdits.CameraEdit.IDENTITY,missing,path)) {
            var c = shot.advance(.001,1,true,s -> {}).camera();
            var t = shot.exposure(c,0,.002);
            near(t.duration(),.004);
            near(t.residual(),.002);
            near(shot.exposure(shot.advance(1,1,true,s -> {}).camera(),.995,1.005).duration(),.01);
            near(shot.exposure(shot.advance(2,1,true,s -> {}).camera(),1.9,2.1).duration(),0);
            near(shot.exposure(shot.advance(3.5,1,true,s -> {}).camera(),3.495,3.505).duration(),.05);
        }
        System.out.println("PASS interpolated origin, orientation, clock, wind, impacts, hull, model, cuts and terrain");
    }
}
