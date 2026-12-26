import dev.spectralgi.NativeBridge;
import dev.spectralgi.OfflineSettings;
import dev.spectralgi.RenderQueue;
import dev.spectralgi.SceneSnapshot;
import java.nio.*;
import java.nio.file.*;
import java.util.Properties;

/**
 * Adaptive warm start across frames: renders `frames` frames of a snapshot (the camera turning 0.3 degrees per frame)
 * for `ms` each, cold (every frame from scratch) and warm (NativeBridge.offlineWarmAdaptive), and prints per frame
 * the image iterations and the error estimates (RenderQueue.metrics).
 * java -cp <jar>;. WarmTest.java <job file> <game dir> <w> <h> <frames> <ms>
 */
public final class WarmTest {
    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(Path.of(a[0]))) { p.load(in); }
        Path scene = Path.of(a[1]).resolve(p.getProperty("scene").replace("\\\\", "\\"));
        int w = Integer.parseInt(a[2]), h = Integer.parseInt(a[3]), frames = Integer.parseInt(a[4]), ms = Integer.parseInt(a[5]);
        var snap = SceneSnapshot.load(scene);
        var settings = OfflineSettings.load(p);
        NativeBridge.loadOffline();
        try {
            snap.uploadOffline();
            run(snap.camera, settings.toNative(snap.cameraMedium), w, h, frames, ms);
        } finally {
            try { NativeBridge.offlineWarmAdaptive(0); }
            finally { NativeBridge.offlineClose(); }
        }
    }

    private static void run(float[] cam0, float[] s, int w, int h, int frames, int ms) {
        for (boolean warm : new boolean[]{false, true}) {
            float[] prev = null;
            for (int f = 0; f < frames; ++f) {
                float[] cam = cam0.clone();
                double ang = Math.toRadians(.3 * f), c = Math.cos(ang), sn = Math.sin(ang);
                for (int v : new int[]{3, 6, 9}) {           // rotate forward / right / up about the world y axis
                    float x = cam[v], z = cam[v + 2];
                    cam[v] = (float)(c * x - sn * z); cam[v + 2] = (float)(sn * x + c * z);
                }
                cam[13] = (float)w / h;
                NativeBridge.offlineWarmAdaptive(!warm || f == 0 ? 0 : f == 2 ? 2 : 1);
                NativeBridge.offlineBegin(w, h, s, cam, prev, true);
                long t0 = System.nanoTime();
                while ((System.nanoTime() - t0) / 1e6 < ms) NativeBridge.offlineRender(1, 0, 0, w, h);
                ByteBuffer sum = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder()), sq = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder());
                NativeBridge.offlineRead(sum, sq, null, null, null);
                var m = RenderQueue.metrics(sum.asFloatBuffer(), sq.asFloatBuffer(), w * h);
                String sm = NativeBridge.offlineAdaptive();
                System.out.printf("%s frame %d: %d image iterations  %s  | %s%n", warm ? "warm" : "cold", f, NativeBridge.offlinePasses(), m,
                        sm.length() > 160 ? sm.substring(0, 160) : sm);
                prev = cam;
            }
        }
    }
}
