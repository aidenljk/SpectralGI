import dev.spectralgi.Headless;
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.*;
import java.nio.file.*;
import java.util.Arrays;
import java.util.List;

/** Portable tests for example packs, hot reload failure modes and capture round trips. */
public final class PackFileTest {
    static void check(boolean v, String m) { if (!v) throw new AssertionError(m); }
    private static void compose(Path dir) throws Exception {
        Path first=dir.resolve("sun.sgi"), second=dir.resolve("fog.sgi"), out=dir.resolve("composed.sgi");
        try {
            Files.writeString(first,"spectralgi 1\nlet k=.92\nsky=value*k\npost=value*.5");
            Files.writeString(second,"\ufeffspectralgi 1\nlet k=.02\npost=value+k\n");
            var a=GraphicsProgram.compile(Files.readString(first));
            var b=GraphicsProgram.compile(Files.readString(second));
            var expected=a.andThen(b);
            String[] command={"pack",first.toString(),second.toString(),"--write",out.toString()};
            Headless.main(command);
            var joined=new PackFile(out);
            check(joined.reload() && joined.error()==null,"written program");
            check(joined.current().fingerprint().equals(expected.fingerprint()),"combined identity");
            try {
                Headless.main(command);
                throw new AssertionError("replaced output");
            } catch (FileAlreadyExistsException good) {}
            Files.writeString(second,"spectralgi 1\npost=value+\n");
            Files.writeString(out,PackFile.join(List.of(first,second)));
            check(joined.reload() && joined.error().contains("Line 7,") &&
                    joined.current().fingerprint().equals(expected.fingerprint()),"incomplete combined edit");
            Files.delete(out);
            try {
                Headless.main(command);
                throw new AssertionError("wrote broken pack");
            } catch (IllegalArgumentException good) {}
            check(!Files.exists(out),"left a partial program");
            Files.writeString(second,"spectralgi 1\n#"+"a".repeat(65500));
            try {
                PackFile.join(List.of(first,second));
                throw new AssertionError("combined pack too large");
            } catch (java.io.IOException good) {}
        } finally {
            Files.deleteIfExists(first);
            Files.deleteIfExists(second);
            Files.deleteIfExists(out);
        }
    }
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        Path scratch = Files.createTempDirectory("sgi-pack-test-");
        Path file = scratch.resolve("graphics.sgi");
        try {
            compose(scratch);
            var pack = new PackFile(file);
            check(!pack.reload() && pack.current().isEmpty(), "missing file");
            int count=0;
            try (var all = Files.list(dir)) {
                for (var p : all.toList()) {
                    if (!p.toString().endsWith(".sgi")) continue;
                    Files.copy(p,file,StandardCopyOption.REPLACE_EXISTING);
                    check(pack.reload() && pack.error() == null && !pack.current().isEmpty(), p+" "+pack.error());
                    count++;
                }
            }
            check(count>=2,"missing example files");
            var good=pack.current();
            check(!pack.reload() && good==pack.current(),"unnecessary reload");
            byte[] saved=Files.readAllBytes(file);
            for (byte[] bad : new byte[][]{{(byte)0xff}, new byte[65537], {}, "spectralgi 1\nsky = unknown".getBytes()}) {
                Files.write(file,bad);
                check(pack.reload() && pack.error()!=null && good==pack.current(),"last good state");
                check(!pack.reload(),"repeated diagnostic");
            }
            Files.write(file,saved);
            check(pack.reload() && pack.error()==null,"restored file");
            var old=Files.getLastModifiedTime(file);
            Files.writeString(file,"spectralgi 1\npost=1");
            Files.setLastModifiedTime(file,old);
            check(pack.reload(),"coarse mtime");
            Files.writeString(file,"spectralgi 1\npost=2");
            Files.setLastModifiedTime(file,old);
            check(pack.reload(),"same size and mtime");
            Files.delete(file);
            check(pack.reload() && pack.current().isEmpty() && pack.error()==null,"uninstall");
            if (args.length>1) {
                var scene=SceneSnapshot.load(Path.of(args[1]));
                check(scene.camera.length>128,"no embedded pack");
                scene.save(file);
                var copy=SceneSnapshot.load(file);
                check(Arrays.equals(scene.camera,copy.camera),"program round trip");
                check(scene.sections.equals(copy.sections) && scene.atlas.equals(copy.atlas),"scene round trip");
                System.out.println("Embedded program "+(scene.camera.length-128)+" floats, "+scene.sections.size()+" sections");
            }
            System.out.println("PASS "+count+" examples, failed edits and reload");
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(scratch);
        }
    }
}
