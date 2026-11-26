import dev.spectralgi.*;
import java.nio.file.*;
import java.util.Properties;

public final class SceneRender {
    public static void main(String[] a) throws Exception {
        NativeBridge.load();
        try {
            Path scene=Path.of(System.getProperty("scene"));
            for(String spec : System.getProperty("jobs","PATH:GPU:15").split(",")) {
                String[] f=spec.split(":");
                Properties p=new Properties();
                p.setProperty("integrator",f[0]); p.setProperty("devices",f[1]); p.setProperty("timeLimit",f[2]);
                p.setProperty("samples","0"); p.setProperty("width",System.getProperty("w","800")); p.setProperty("height",System.getProperty("h","467"));
                p.setProperty("denoiser","OIDN"); p.setProperty("noiseThreshold",System.getProperty("noise","0")); p.setProperty("strict","true"); p.setProperty("mergeRadius",System.getProperty("radius","0.03"));
                RenderQueue.Job job=new RenderQueue.Job();
                job.id="test-"+f[0].toLowerCase(); job.scene=scene; job.settings=OfflineSettings.load(p);
                long t0=System.nanoTime();
                RenderQueue.renderPhoto(job);
                System.out.printf("%s on %s: %.1f s, %d passes, last measured relative error %.4f%n",f[0],f[1],(System.nanoTime()-t0)*1e-9,job.samples,job.noise);
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
