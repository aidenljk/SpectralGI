import dev.spectralgi.*;
import java.io.*;
import java.nio.file.*;
import java.util.Properties;
import java.util.zip.GZIPInputStream;

/** Stop each run after it advances. Change devices without changing the underlying estimator. */
public final class CheckpointDevicesTest {
    static final Path cp=Path.of("spectralgi/renders/device-switch/checkpoint.bin");
    static int[] progress() throws Exception {
        try (var in=new DataInputStream(new GZIPInputStream(Files.newInputStream(cp)))) {
            in.readInt();
            if(in.readInt()!=4) throw new AssertionError("checkpoint version");
            in.readUTF();
            int budget=in.readInt();
            in.readInt(); in.readDouble();
            return new int[]{budget,in.readInt(),in.readInt(),in.readInt()};
        }
    }
    static void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        if(Files.exists(cp.getParent())) throw new IllegalStateException("Use a fresh test directory");
        var job=new RenderQueue.Job();
        job.id="device-switch";
        job.scene=Path.of(args[0]);
        var p=new Properties();
        p.setProperty("width","128"); p.setProperty("height","72");
        p.setProperty("integrator","PATH"); p.setProperty("mode","MANUAL");
        p.setProperty("denoiser","NONE"); p.setProperty("png","false"); p.setProperty("exr","false");
        p.setProperty("samples","50000");
        NativeBridge.loadOffline();
        try {
            RenderQueue.renderPhoto(job,()->true);
            check(!Files.exists(cp.getParent()),"empty output on immediate pause");
            int[] prev=new int[4];
            for(String devices:new String[]{"CPU","GPU","BOTH","GPU","CPU"}) {
                p.setProperty("devices",devices);
                job.settings=OfflineSettings.load(p);
                int limit=prev[0]+2;
                // An edge, not a persistent flag. Re-polling a consumed pause
                // during final readback used to lose the checkpoint.
                boolean[] asked={false};
                RenderQueue.renderPhoto(job,()->{
                    if(job.samples<limit || asked[0]) return false;
                    asked[0]=true;
                    return true;
                });
                check(asked[0],"pause callback ignored");
                int[] now=progress();
                System.out.printf("%s progress %d CPU %d seed %d GPU %d%n",devices,now[0],now[1],now[2],now[3]);
                check(now[0]>prev[0] && now[0]==job.samples,"stopping budget");
                check(now[2]>=now[1] && now[2]>=prev[2],"CPU stream");
                if(devices.equals("CPU")) check(now[3]==prev[3] && now[1]>prev[1],"CPU work");
                if(devices.equals("GPU")) check(now[3]>prev[3] && now[2]==prev[2],"GPU work");
                prev=now;
            }
            p.setProperty("samples",""+(prev[0]+3));
            job.settings=OfflineSettings.load(p);
            // A late I/O error must leave the preceding recovery point intact.
            Path report=cp.resolveSibling("render.txt");
            Files.move(report, cp.resolveSibling("paused.txt"));
            Files.createDirectory(report);
            Path sentinel=Files.createFile(report.resolve("occupied"));
            byte[] saved=Files.readAllBytes(cp);
            try {
                RenderQueue.renderPhoto(job);
                throw new AssertionError("Published over a non-empty directory");
            } catch(IOException expected) {
                check(job.samples==prev[0]+3, "failed before publication");
                check(java.util.Arrays.equals(saved,Files.readAllBytes(cp)), "lost checkpoint on export failure");
            } finally {
                Files.delete(sentinel);
                Files.delete(report);
            }
            RenderQueue.renderPhoto(job);
            check(job.samples==prev[0]+3 && !Files.exists(cp),"exact CPU stop");
            System.out.println("PASS CPU and GPU resume");
        } finally { NativeBridge.offlineClose(); }
    }
}
