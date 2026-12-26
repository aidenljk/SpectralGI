package dev.spectralgi;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Run with a private empty working directory. No game, GPU or large files. */
public final class JobArchiveTest {
    static void check(boolean ok,String reason) { if(!ok) throw new AssertionError(reason); }
    @FunctionalInterface interface Attempt { void run() throws IOException; }
    static void rejects(Attempt call) {
        try { call.run(); throw new AssertionError("unexpected success"); }
        catch (IOException expected) { /* rejected */ }
    }
    static void entry(ZipOutputStream z,String name,String text) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        z.closeEntry();
    }
    static void limited() throws IOException {
        byte[] payload=new byte[16384];
        for(int k=0;k<payload.length;k++) payload[k]=(byte)k;
        for(int allowed:new int[]{0,1,37,1024,16383,16384,16385}) {
            var input=new ByteArrayInputStream(payload);
            var out=new ByteArrayOutputStream();
            byte[] chunk=new byte[137];
            if (allowed<payload.length) {
                rejects(()->JobArchive.copy(input,out,chunk,allowed));
                check(out.size()<=allowed,"over budget");
                check(input.available()==payload.length-allowed-1,"excessive reads");
            } else {
                check(JobArchive.copy(input,out,chunk,allowed)==payload.length,"length");
                check(Arrays.equals(out.toByteArray(),payload),"payload");
            }
        }
    }
    public static void main(String[] args) throws Exception {
        limited();
        Path dir=Files.createTempDirectory(Path.of("."),"archive-");
        Path archive=dir.resolve("data.sgjob");
        Path root=dir.resolve("staging");
        for(String kind:new String[]{"photo","cinema"}) {
            boolean movie=kind.equals("cinema");
            var job=new RenderQueue.Job();
            job.id="plate-"+kind;
            job.settings=new OfflineSettings();
            if(movie) {
                job.settings.shutter = new dev.spectralgi.api.Shutter(137.5,7);
                job.settings.interpolate = false;
                job.settings.exr = false;
            }
            job.scene=dir.resolve(movie?"scene":"input.sgscene");
            job.type=kind;
            if(movie) {
                Files.createDirectories(job.scene.resolve("aux"));
                Files.writeString(job.scene.resolve("base.sgscene"),"source");
                Files.writeString(job.scene.resolve("aux/motion.bin"),"changes");
                rejects(()->RenderQueue.exportJob(job,job.scene.resolve("export.sgjob")));
            } else {
                Files.writeString(job.scene,"source");
                rejects(()->RenderQueue.exportJob(job,job.scene));
            }
            RenderQueue.exportJob(job,archive);
            byte[] valid=Files.readAllBytes(archive);
            var copy=RenderQueue.importJob(archive);
            var next=RenderQueue.importJob(archive);
            check(!Files.isSameFile(copy.scene,next.scene),"clobbered an existing job");
            check(copy.type.equals(kind) && copy.settings.seed==job.settings.seed,"metadata");
            if(movie) {
                var plan = CinemaPlan.defaults(copy.settings);
                check(plan.shutter().equals(job.settings.shutter) && !plan.interpolate() && !plan.exr() && plan.png(),
                        "cinema output and shutter settings lost");
                var photo = new OfflineSettings();
                String before = RenderCheckpoint.start(photo,32,16,"test").signature;
                photo.shutter = plan.shutter();
                photo.interpolate = true;
                check(before.equals(RenderCheckpoint.start(photo,32,16,"test").signature),"movie altered a photo");
            }
            check("source".equals(Files.readString(movie?copy.scene.resolve("base.sgscene"):copy.scene)),"scene");
            if(movie) check("changes".equals(Files.readString(copy.scene.resolve("aux/motion.bin"))),"folder");
            job.scene=dir.resolve("unavailable");
            rejects(()->RenderQueue.exportJob(job,archive));
            check(Arrays.equals(valid,Files.readAllBytes(archive)),"lost previous export");
        }
        for(String bad:new String[]{"unexpected","scene/../moved","scene/aux/./file","scene/","scene.sgscene"}) {
            try(var zip=new ZipOutputStream(Files.newOutputStream(archive))) {
                entry(zip,"job.properties","type=cinema\n");
                entry(zip,"scene/base.sgscene","base");
                entry(zip,bad,"x");
            }
            rejects(()->JobArchive.open(archive,root).close());
            try(var children=Files.list(root)) { check(children.findAny().isEmpty(),"left staging data"); }
        }
        System.out.println("PASS budget, photo, recording, queue collisions, invalid exports and staging cleanup");
    }
}
