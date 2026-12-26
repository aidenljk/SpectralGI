package dev.spectralgi;

import dev.spectralgi.api.Shutter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** Render a translating light panel over a floor. A three-stratum exposure
 * must equal three independent, seed-matched instantaneous films. */
public final class ShutterRenderTest {
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static SceneSnapshot.Section panel(boolean moving, float x) {
        ByteBuffer b = bytes(100);
        float h = moving ? .14f : 5, z = moving ? .85f : 5;
        for (int i=0; i<4; i++) {
            b.putFloat(x+(i<2?-h:h)).putFloat(moving ? 1 : 0).putFloat(8+(i==0||i==3?-z:z));
            b.putFloat(.5f).putFloat(.5f).putInt(moving ? 0xff0080ff : 0xff202020);
        }
        return new SceneSnapshot.Section(0,moving ? SceneSnapshot.ENTITY_KEY_Y : 0,0,1,
                b.putInt(moving ? 5|(1<<18)|(3<<19) : 0).flip());
    }

    static void source(Path dir) throws Exception {
        var scene = new SceneSnapshot();
        scene.width = 96;
        scene.height = 64;
        scene.atlasW = scene.atlasH = 1;
        scene.atlas = bytes(4).putInt(0,-1);
        float[] c = scene.camera;
        c[0]=c[2]=8;
        c[1]=4;
        c[4]=c[11]=-1;
        c[6]=c[15]=c[17]=c[27]=1;
        c[12]=.4f; c[13]=1.5f; c[18]=10; c[23]=32;
        scene.sections.add(panel(false,8));
        scene.sections.add(panel(true,6.8f));
        try (var writer = RecordingWriter.create(dir,scene)) {
            writer.frame(0,c,0,0,1);
            writer.frame(1,c,0,0,1,List.of(panel(true,9.2f)));
            writer.finish();
        }
    }

    static float[] render(RenderQueue.Job job, Shutter shutter, int frame, int fps, int seed) throws Exception {
        var plan = new CinemaPlan(frame,frame+1,true,false,false,true,null,null,null,shutter,true);
        job.settings.fps = fps;
        job.settings.seed = seed;
        job.id = "panel-" + System.nanoTime();
        Cinema.render(job, ()->false, SceneEdits.CameraEdit.IDENTITY,plan);
        if (job.progress != 1) throw new AssertionError("Incomplete movie job");
        Path exr = job.output().resolve(CinemaIndex.stem(frame)+".exr");
        return FilmImage.rgb(exr).pixels();
    }

    static void checkPhoto(Path dir) throws Exception {
        String id = "storage-" + System.nanoTime();
        for (String mode : List.of("full","exr","png")) {
            Headless.main(new String[]{"photo",dir.resolve("base.sgscene").toString(),id+mode,"--output",mode,
                    "--integrator","path","--samples","16","--seed","775","--denoiser","none"});
        }
        Path full = RenderQueue.RENDERS.resolve(id+"full"), png = full.resolveSibling(id+"png");
        Path exr = full.resolveSibling(id+"exr");
        if (Files.mismatch(full.resolve("beauty.exr"), exr.resolve("beauty.exr")) != -1 ||
                Files.mismatch(full.resolve("final.png"),png.resolve("final.png")) != -1 ||
                Files.exists(exr.resolve("final.png"))) throw new AssertionError("Inconsistent output mode");
        try (var files = Files.list(png)) {
            if (files.count() != 2 || Files.readString(png.resolve("render.txt")).contains("beauty.exr"))
                throw new AssertionError("Unrequested sidecars");
        }
    }

    public static void main(String[] args) throws Exception {
        var job = new RenderQueue.Job();
        job.type = "cinema";
        job.scene = Files.createTempDirectory(Path.of("."),"shutter-").resolve("panel");
        source(job.scene);
        var s = job.settings = OfflineSettings.cinema();
        s.denoiser = OfflineSettings.Denoiser.NONE;
        s.adaptive = false;
        s.strict = true;
        s.samples = 16;
        s.filterRadius = .5f;
        s.devices = Boolean.getBoolean("cpu") ? OfflineSettings.Devices.CPU : OfflineSettings.Devices.GPU;
        var shutter = new Shutter(180,3);
        // A stopped queue in the same process must not abort standalone photos or movies.
        RenderQueue.stop();
        if (s.devices == OfflineSettings.Devices.GPU) checkPhoto(job.scene);
        NativeBridge.loadOffline();
        try {
            if (s.devices == OfflineSettings.Devices.GPU) {
                var plan = new CinemaPlan(0,1,true,true,false,true,null,null,null,shutter,true);
                job.id = "interrupted-" + System.nanoTime();
                job.settings.samples = 250;
                Cinema.render(job, () -> job.samples >= 4, SceneEdits.CameraEdit.IDENTITY,plan);
                if (job.samples != 4 || Files.exists(job.output().resolve("frame-00000.exr")) || job.progress >= 1)
                    throw new AssertionError("Cancellation after " + job.samples + " passes");
                job.settings.samples = 16;
            }
            float[] open = render(job,shutter,1,2,775);
            float[][] reference = new float[3][];
            for (int k=0;k<3;k++)
                reference[k] = render(job,Shutter.INSTANT,5+k,12,shutter.seed(775,k));
            double error = 0, signal = 0, motion = 0;
            for (int p=0; p<open.length; p++) {
                double sum = 0;
                for (var frame:reference) sum += frame[p];
                error += Math.abs(open[p]-sum/3);
                motion += Math.abs(open[p]-reference[1][p]);
                signal += Math.abs(sum/3);
            }
            System.out.printf(Locale.ROOT,"%s relative L1 %.9g vs stopped %.6f%n",s.devices,error/signal,motion/signal);
            if (!(signal > 0 && motion/signal > .05 && error/signal < 2e-5))
                throw new AssertionError("Incorrect temporal integration");
            System.out.println("PASS moving light exposure and fixed-seed independent linear frame average");
        } finally { NativeBridge.offlineClose(); }
    }
}
