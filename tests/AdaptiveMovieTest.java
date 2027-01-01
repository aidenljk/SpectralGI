package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Repeated observation of a stationary luminous edge. Compare only linear
 * frames, without lens motion, a temporal denoiser or image processing. */
public final class AdaptiveMovieTest {
    private static ByteBuffer bytes(int n) {
        return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
    }
    private static void recording(Path dir) throws Exception {
        SceneSnapshot scene = new SceneSnapshot();
        scene.width=49;
        scene.height=33;
        scene.atlasW=scene.atlasH=1;
        scene.atlas=bytes(4).putInt(0,-1);
        float[] c=scene.camera;
        c[0]=c[2]=8;
        c[1]=4;
        c[4]=c[11]=-1;
        c[6]=c[15]=c[27]=1;
        c[12]=.45f;
        c[13]=scene.width/(float)scene.height;
        c[18]=10;
        c[23]=32;
        // The middle pixel column straddles the boundary. A constant
        // stream here repeats its coverage error across the take.
        ByteBuffer mesh=bytes(100);
        for(int i=0;i<4;i++) {
            mesh.putFloat(i<2?3:8).putFloat(0).putFloat(i==0||i==3?3:13);
            mesh.putFloat(.5f).putFloat(.5f).putInt(0xffbbbbbb);
        }
        scene.sections.add(new SceneSnapshot.Section(0,0,0,1,mesh.putInt(5|(1<<18)|(3<<19)).flip()));
        try(var writer=RecordingWriter.create(dir,scene)) {
            writer.frame(0,c,0,0,1);
            writer.frame(1,c,0,0,1);
            writer.finish();
        }
    }
    private static float[] plane(RenderQueue.Job job, int f) throws Exception {
        return FilmImage.rgb(job.output().resolve(CinemaIndex.stem(f)+".exr")).pixels();
    }
    private static void color(RenderQueue.Job job, int f) throws Exception {
        Path out=job.output();
        String stem=CinemaIndex.stem(f);
        var expected=FilmImage.rgb(out.resolve(stem+".exr")).nonnegativeRgb();
        var actual=FilmImage.rgb(out.resolve(stem+"-color.exr"));
        if(actual.width()!=expected.width() || actual.height()!=expected.height()
                || !Arrays.equals(expected.pixels(),actual.pixels()))
            throw new AssertionError("wrong color plane for "+stem);
        for(float value:actual.pixels()) if(!(value>=0 && Float.isFinite(value)))
            throw new AssertionError("invalid color channel "+value);
    }
    public static void main(String[] args) throws Exception {
        var job=new RenderQueue.Job();
        job.type="cinema";
        job.scene=Files.createTempDirectory(Path.of("."),"edge-").resolve("static");
        recording(job.scene);
        var s=job.settings=OfflineSettings.cinema();
        s.denoiser=OfflineSettings.Denoiser.NONE;
        s.adaptive=true;
        s.adaptiveMerging=false;
        s.strict=true;
        s.seed=7369;
        s.samples=12;
        s.fps=6;
        s.dispersion=s.waterDispersion=false;
        s.devices=OfflineSettings.Devices.GPU;
        s.filterRadius=.5f;
        if(s.cinemaColorExr) throw new AssertionError("extra frames must be opt-in");
        var options=new HashMap<>(Map.of("output","exr","end-frame","6","resume","on","color-exr","on"));
        var plan=CinemaPlan.take(s,options);
        if(!s.cinemaColorExr || !options.isEmpty()) throw new AssertionError("color switch");
        job.id="fixed-"+System.nanoTime();
        NativeBridge.loadOffline();
        try {
            Cinema.render(job,()->false,SceneEdits.CameraEdit.IDENTITY,plan);
            if(job.progress!=1) throw new AssertionError("incomplete sequence");
            for(int i=0;i<6;++i) color(job,i);
            double sum=0,change=0,weight=0;
            // Compare pairs after guide training. The first frame has a
            // different iteration count because of the measuring passes.
            for(int f=2;f<6;f++) {
                float[] a=plane(job,f-1), b=plane(job,f);
                double den=0,delta=0,edge=0;
                for(int y=0;y<33;y++) {
                    int k=(y*49+24)*3+1;
                    double bright=b[k-12];
                    den+=bright;
                    edge+=b[k];
                    delta+=Math.abs(a[k]-b[k]);
                }
                System.out.printf(Locale.ROOT,"frame %d edge %.6f interframe %.6f illuminated %.6f%n",
                        f,edge/den,delta/den,den/33);
                sum+=edge; change+=delta; weight+=den;
            }
            if(!(weight>0 && sum/weight>.15 && sum/weight<.85))
                throw new AssertionError("edge coverage "+sum/weight);
            if(!(change/weight>.005)) throw new AssertionError("repeated warm stream "+change/weight);
            Path first=job.output().resolve(CinemaIndex.stem(0)+".exr");
            var timestamp=Files.getLastModifiedTime(first);
            Files.delete(job.output().resolve(CinemaIndex.stem(4)+"-color.exr"));
            Cinema.render(job,()->false,SceneEdits.CameraEdit.IDENTITY,plan);
            color(job,4);
            if(!Files.getLastModifiedTime(first).equals(timestamp))
                throw new AssertionError("resume rewrote an intact frame");
            System.out.println("PASS linear color sequence and missing-plane recovery");
            System.out.println("PASS distinct warm exposures at a stationary edge");
        } finally {NativeBridge.offlineClose();}
    }
}
