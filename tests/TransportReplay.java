import dev.spectralgi.NativeBridge;
import dev.spectralgi.SceneSnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import static java.nio.file.StandardOpenOption.*;

/** Capture a raw reference with -Drecord=true. Run again with the same scene,
 * frame count, flags and reference path to compare every signed sample.
 * Use separate JVMs and SPECTRALGI_READ_SAMPLE=1 for both runs. */
public final class TransportReplay {
    static final int W = Integer.getInteger("w", 256), H = Integer.getInteger("h", 160);
    static final int FRAMES = Integer.getInteger("frames", 24), FLAGS = Integer.getInteger("flags", 1061);
    static final int BOUNCES = Integer.getInteger("bounces", 12);

    public static void main(String[] args) throws Exception {
        boolean record = Boolean.getBoolean("record");
        if (args.length != 2 || !"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalArgumentException("Set SPECTRALGI_READ_SAMPLE=1 for both runs and pass scene and reference");
        SceneSnapshot scene = SceneSnapshot.load(Path.of(args[0]));
        float[] camera = scene.camera.clone();
        String pack = System.getProperty("pack");
        if (pack != null) {
            String source = java.nio.file.Files.readString(Path.of(pack));
            var program = dev.spectralgi.api.GraphicsProgram.compile(source);
            camera = dev.spectralgi.api.GraphicsProgram.embedded(camera).overlay(program).apply(camera);
        }
        camera[13] = (float)W/H;
        int size = Math.multiplyExact(Math.multiplyExact(W, H), 16);
        var frame = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        var ref = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        var digest = MessageDigest.getInstance("SHA-256");
        long changed = 0;
        double energy = 0, error = 0, maximum = 0, total = 0;
        NativeBridge.load();
        try (var file = record ? FileChannel.open(Path.of(args[1]), CREATE_NEW, WRITE) :
                                 FileChannel.open(Path.of(args[1]), READ)) {
            if (!record && file.size() != (long)FRAMES * size) throw new AssertionError("reference length");
            scene.uploadRealtime();
            for (int k = 0; k < FRAMES; k++) {
                NativeBridge.renderAt(0, W, H, camera, FLAGS, BOUNCES, 0, scene.cameraMedium);
                NativeBridge.readLinear(frame.clear());
                digest.update(frame.duplicate());
                if (record) {
                    while (frame.hasRemaining()) file.write(frame);
                } else {
                    ref.clear();
                    while (ref.hasRemaining()) if (file.read(ref) < 0) throw new AssertionError("short read");
                }
                for (int i = 0; i < size; i += 4) {
                    float x = frame.getFloat(i), y = record ? x : ref.getFloat(i);
                    if (!Float.isFinite(x) || !Float.isFinite(y)) throw new AssertionError("nonfinite " + k + "/" + i);
                    if (Float.floatToIntBits(x) != Float.floatToIntBits(y)) changed++;
                    if (i % 16 == 12) {
                        if (x != y) throw new AssertionError("film weight " + i);
                        continue;
                    }
                    double e = (double)x-y;
                    energy += (double)y*y;
                    error += e*e;
                    maximum = Math.max(maximum, Math.abs(e));
                    total += x;
                }
            }
        } finally { NativeBridge.close(); }
        long samples = (long)FRAMES*W*H;
        double rms = Math.sqrt(error/Math.max(1e-30, energy));
        System.out.printf(Locale.ROOT, "%s flags=%d samples=%d mean=%.8g changed=%d relativeRMS=%.8g max=%.8g SHA256=%s%n",
                record ? "record" : "compare", FLAGS, samples, total/(3*samples), changed,
                rms, maximum, HexFormat.of().formatHex(digest.digest()));
        if (!(energy > 0 && rms <= Double.parseDouble(System.getProperty("tolerance", "0"))))
            throw new AssertionError("transport replay mismatch or black reference");
    }
}
