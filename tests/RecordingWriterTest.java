package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.HullTrack;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Exercise the public writer without a render context or game classes. */
public final class RecordingWriterTest {
    private static void check(boolean ok,String reason) { if(!ok) throw new AssertionError(reason); }
    @FunctionalInterface interface Call { void run() throws IOException; }
    private static void rejects(Call call) {
        try { call.run(); } catch(IOException expected) { return; }
        throw new AssertionError("invalid recording accepted");
    }

    public static void main(String[] args) throws Exception {
        Path parent=Files.createTempDirectory(Path.of("."),"writer-");
        Path dir=parent.resolve("shot");
        var base=new SceneSnapshot();
        base.atlasW=base.atlasH=4;
        base.atlasUvRows=2;
        base.atlas=ByteBuffer.allocateDirect(64);
        base.camera=new float[128];
        rejects(()->RecordingWriter.create(dir,base));
        base.width=128;
        base.height=72;
        var c=Environment.from(base.camera).waves(true,1)
                .hull(new HullTrack(63,0,.1f,1, -2,2, -1,2, -.2f,2.1f)).snapshot();
        var mesh=ByteBuffer.allocateDirect(100);
        var moved=new SceneSnapshot.Section(1,8196,3,1,mesh);
        var delete=new SceneSnapshot.Section(1,8196,3,0,ByteBuffer.allocate(0));
        try(var w=RecordingWriter.create(dir,base)) {
            w.frame(0,c,10,-10,.5f,List.of(moved));
            check(!Files.exists(dir),"premature publish");
        }
        check(!Files.exists(dir),"uncommitted shot escaped");
        try(var list=Files.list(parent)) {check(list.count()==0,"leaked staging directory");}
        // The game gives the writer exclusive ownership of a detached
        // base. Stop immediately, then try an I/O failure and an abort.
        for(int state=0;state<3;state++) {
            var target=parent.resolve("async");
            base.width=state==1?0:128;
            try(var writer=RecordingWriter.capture(target,base)) {
                if(state==1) rejects(writer::finish);
                else {
                    writer.frame(0,c,0,0,1);
                    if(state==0) writer.finish();
                }
            }
            if(state==0) {
                check(SceneSnapshot.load(target.resolve("base.sgscene")).width==128,"unpublished base");
                check(FrameStream.inspect(target,SceneEdits.CameraEdit.IDENTITY).frames()==1,"missing first frame");
                for (String f:List.of("frames.bin.gz","base.sgscene")) Files.delete(target.resolve(f));
                Files.delete(target);
            }
            try(var list=Files.list(parent)) { check(list.count()==0,"incomplete background close"); }
        }
        // Two publishers target the same new directory. The loser must
        // leave all data from the first publisher intact.
        try(var w=RecordingWriter.create(dir,base);var later=RecordingWriter.create(dir,base)) {
            mesh.put(0,(byte)42);
            w.frame(0,c,12,-10,.5f,List.of(moved));
            mesh.put(0,(byte)43);
            w.frame(.1f,c,14,-10,.5f,List.of(moved));
            w.texture(.1f,0,0,2,2,new byte[16]);
            rejects(()->w.texture(.09f,0,0,2,2,new byte[16]));
            rejects(()->w.texture(.1f,0,0,3,2,new byte[24]));
            rejects(()->w.texture(.1f,3,0,2,2,new byte[16]));
            rejects(()->w.texture(.1f,2,0,2,2,new byte[12]));
            w.texture(.2f,2,0,2,2,new byte[16]);
            rejects(()->w.texture(.3f,2,0,1,1,new byte[4]));
            rejects(()->w.frame(0,c,0,0,1));
            rejects(()->w.frame(Float.NaN,c,0,0,1));
            rejects(()->w.frame(.2f,c,0,Double.NaN,1));
            rejects(()->w.frame(.2f,new float[31],0,0,1));
            float[] bad=c.clone();
            bad[139]=9;
            rejects(()->w.frame(.2f,bad,0,0,1));
            var invalid=new SceneSnapshot.Section(4,1,2,2,mesh);
            rejects(()->w.frame(.2f,c,0,0,1,List.of(invalid)));
            var tooLarge=new SceneSnapshot.Section(4,1,2,(1<<20)+1,mesh);
            rejects(()->w.frame(.2f,c,0,0,1,List.of(tooLarge)));
            w.frame(.2f,base.camera,14,-10,1,List.of(delete));
            w.frame(.3f,c,26,-10,1);
            check(Files.isSameFile(w.finish(),dir),"wrong directory");
            rejects(w::finish);
            rejects(()->w.frame(.5f,c,0,0,1));
            later.frame(0,c,1,2,1);
            rejects(later::finish);
            rejects(()->RecordingWriter.create(dir,base));
        }
        try(var list=Files.list(parent)) {check(list.count()==1,"failed publish leaked");}
        var summary=FrameStream.inspect(dir,SceneEdits.CameraEdit.IDENTITY);
        check(summary.frames()==4 && summary.duration()==.3f,"frame count and duration");
        var saved=SceneSnapshot.load(dir.resolve("base.sgscene"));
        check(Cinema.readTextures(dir,saved).size()==2,"texture replay");
        var calls=new ArrayList<Integer>();
        try(var r=new FrameStream(dir,SceneEdits.CameraEdit.IDENTITY)) {
            var a=r.advance(0,s->calls.add((int)s.quads().get(0)));
            check(a.originX()==12 && a.originZ()==-10 && a.exposure()==.5f,"view");
            check(Environment.from(a.camera()).hull().size()==3,"pressure replay");
            var b=r.advance(.2f,s->calls.add(s.count()));
            check(Environment.from(b.camera()).hull()==null,"hull removal");
            var end=r.advance(1,s->calls.add(500));
            check(end.originX()==26 && calls.equals(List.of(42,0)),"geometry changes "+calls);
        }
        for(String file:List.of("frames.bin.gz","textures.bin.gz","base.sgscene")) Files.delete(dir.resolve(file));
        Files.delete(dir);
        // A game capture can fail before writing the next frame or on
        // a race to publish. Its last good data must still be recoverable.
        for (boolean race : new boolean[]{false,true}) {
            Path target=parent.resolve("recovery");
            Path keep;
            try (var w=RecordingWriter.create(target,base)) {
                w.frame(.3f,c,1,2,1);
                if (race) {
                    Files.createDirectory(target);
                    rejects(w::finish);
                }
                keep=w.preserve(new IOException("capture interrupted"));
                check((Files.isSameFile(keep,target))!=race,"wrong recovery path");
            }
            check(FrameStream.inspect(keep,SceneEdits.CameraEdit.IDENTITY).frames()==1,"lost capture");
            for (String file:List.of("frames.bin.gz","base.sgscene")) Files.delete(keep.resolve(file));
            Files.delete(keep);
            if (race) Files.delete(target);
        }
        Files.delete(parent);
        System.out.println("PASS streaming writer, snapshots, mesh and texture updates, validation, abort and competing publishers");
    }
}
