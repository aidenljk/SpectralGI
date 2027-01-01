import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.LiveDisplay;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** No game or graphics driver required. Optional argument: a real legacy snapshot. */
public final class SceneFormatTest {
    static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }
    static void reject(Path p) throws Exception {
        try { SceneSnapshot.load(p); }
        catch (IOException expected) { return; }
        throw new AssertionError("Accepted a corrupt scene");
    }
    static void largeMaps() throws Exception {
        Path file=Path.of("map-test.sgscene"), single=Path.of("single.sgscene");
        var s=new SceneSnapshot();
        s.width=320; s.height=180;
        s.atlasW=s.pbrW=2048; s.atlasH=s.pbrH=1027; s.atlasUvRows=1024;
        int n=s.atlasW*s.atlasH*4;
        s.atlas=ByteBuffer.allocateDirect(n);
        s.spec=ByteBuffer.allocateDirect(n);
        s.normal=ByteBuffer.allocateDirect(n);
        var rng=new Random(9791);
        var row=new byte[s.atlasW*4];
        for (var map:List.of(s.atlas,s.spec,s.normal)) {
            for (int j=0;j<s.atlasH;++j) {
                if (j%101==0) rng.nextBytes(row);
                map.put(row);
            }
            map.flip();
        }
        s.save(file);
        try (var in=new GZIPInputStream(Files.newInputStream(file));
             var out=new GZIPOutputStream(Files.newOutputStream(single))) {
            in.transferTo(out);
        }
        var decoded=SceneSnapshot.load(file);
        check(decoded.fingerprint().equals(SceneSnapshot.load(single).fingerprint()),"logical record changed");
        check(Arrays.equals(s.camera,SceneSnapshot.readView(file).camera()),"bad view on large scene");
        check(decoded.atlas.equals(s.atlas) && decoded.spec.equals(s.spec) && decoded.normal.equals(s.normal),
                "changed material maps");
        try (var ch=java.nio.channels.FileChannel.open(file,StandardOpenOption.WRITE)) {
            ch.truncate(ch.size()-4);
        }
        reject(file);
        Files.delete(file);
        Files.delete(single);
    }
    public static void main(String[] args) throws Exception {
        largeMaps();
        SceneSnapshot scene = new SceneSnapshot();
        scene.width=80; scene.height=60;
        scene.atlasW=1; scene.atlasH=1;
        scene.atlas=ByteBuffer.allocateDirect(4).putInt(-1).flip();
        scene.sections.add(new SceneSnapshot.Section(2,-1,31,1,ByteBuffer.allocateDirect(100)));
        Path p=Path.of("test.sgscene");
        scene.save(p);
        byte[] original=Files.readAllBytes(p);
        scene.atlas.limit(1);
        try { scene.save(p); throw new AssertionError("Incomplete atlas"); } catch(IOException expected) { }
        check(Arrays.equals(original,Files.readAllBytes(p)), "Failed save overwrote scene");
        scene=SceneSnapshot.load(p);
        check(scene.camera.length==32 && scene.sections.get(0).count()==1,"v3");
        byte[] raw;
        try(var in=new GZIPInputStream(Files.newInputStream(p))) {raw=in.readAllBytes();}
        for(int version=1;version<=2;version++){
            try(var out=new GZIPOutputStream(Files.newOutputStream(p))) {
                ByteBuffer.wrap(raw).putInt(4,version);
                out.write(raw,0,164+(version==2?4:0)); out.write(raw,180,raw.length-180);
            }
            check(SceneSnapshot.load(p).sections.size()==1,"v"+version);
        }
        ByteBuffer.wrap(raw).putInt(4,3).putInt(188,0x7fffffff);
        try(var out=new GZIPOutputStream(Files.newOutputStream(p))) {out.write(raw);}
        reject(p);
        Files.write(p,Arrays.copyOf(original,original.length-2));
        reject(p);
        var tiers = new SceneSnapshot.LiveTiers(80, 3, 12.8f, 176);
        check(scene.liveTiers.equals(SceneSnapshot.LiveTiers.DEFAULT), "legacy distances");
        scene.liveTiers = tiers;
        scene.save(p);
        check(SceneSnapshot.load(p).liveTiers.equals(tiers), "v5 base camera");
        check(SceneSnapshot.readView(p).camera().length == 32, "v5 base camera view");
        try (var in = new GZIPInputStream(Files.newInputStream(p))) { raw = in.readAllBytes(); }
        check(ByteBuffer.wrap(raw).getInt(4) == 5, "v5 record");
        for (int at : new int[]{4, 8, 12, 16}) {
            byte[] bad = raw.clone();
            ByteBuffer.wrap(bad).putFloat(bad.length - at, Float.NaN);
            try (var out = new GZIPOutputStream(Files.newOutputStream(p))) { out.write(bad); }
            reject(p);
            try { SceneSnapshot.readView(p); throw new AssertionError("Corrupt tiers in view"); }
            catch (IOException expected) { }
        }
        scene.save(p);
        check(SceneSnapshot.load(p).liveDisplay == null, "no invented display");
        scene.liveDisplay = new LiveDisplay(.66f,.87f,1,
                new LiveDisplay.Fog(-.25f,125,true,.8f,.99f,.66f,.87f,.205f));
        scene.save(p);
        var replay = SceneSnapshot.load(p);
        check(scene.liveDisplay.equals(replay.liveDisplay) && scene.liveTiers.equals(replay.liveTiers), "v6 display");
        check(Arrays.equals(SceneSnapshot.readView(p).camera(),scene.camera), "display outside the lens");
        try (var in = new GZIPInputStream(Files.newInputStream(p))) { raw = in.readAllBytes(); }
        check(ByteBuffer.wrap(raw).getInt(4) == 6, "v6 record");
        for (int at = 4; at <= 44; at += 4) {
            byte[] bad = raw.clone();
            ByteBuffer.wrap(bad).putFloat(bad.length-at,Float.NaN);
            try (var out = new GZIPOutputStream(Files.newOutputStream(p))) { out.write(bad); }
            reject(p);
            try { SceneSnapshot.readView(p); throw new AssertionError("Corrupt display in view"); }
            catch (IOException expected) { }
        }
        scene.liveTiers = SceneSnapshot.LiveTiers.DEFAULT;
        if (args.length>0) scene=SceneSnapshot.load(Path.of(args[0]));
        scene.camera=Arrays.copyOf(scene.camera,128); scene.camera[65]=.6125f;
        scene.save(p);
        var after=SceneSnapshot.load(p);
        check(Arrays.equals(scene.camera,after.camera),"extended camera");
        check(after.liveTiers.equals(scene.liveTiers), "extended camera tiers");
        scene.liveTiers = tiers;
        scene.camera=dev.spectralgi.api.Environment.from(scene.camera).whitecaps(.65f)
                .cloudDisplacement(-54326718.025,779333.6).convection(true).snapshot();
        scene.camera=dev.spectralgi.api.GraphicsProgram.compile("spectralgi 1\npost=value").apply(scene.camera);
        scene.save(p);
        after=SceneSnapshot.load(p);
        check(Arrays.equals(scene.camera,after.camera),"scene options and program");
        check(after.liveTiers.equals(tiers), "tiers with graphics");
        check(Objects.equals(after.liveDisplay,scene.liveDisplay), "display with graphics");
        check(Arrays.equals(scene.camera,SceneSnapshot.readView(p).camera()),"view options and program");
        check(scene.atlas.equals(after.atlas) && Objects.equals(scene.normal,after.normal)
                && Objects.equals(scene.spec,after.spec) && scene.sections.equals(after.sections),"scene content");
        System.out.println("PASS v1-6, invalid buffers, gzip integrity, failed save and "+after.sections.size()+" sections");
    }
}
