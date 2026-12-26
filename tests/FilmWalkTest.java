package dev.spectralgi;

import dev.spectralgi.api.Lens;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

/** Compare a whole pass with explicitly submitted tiles. The same seeds
 * must give identical film, variance, guides and motion with any partition.
 * Use -Dw=3840 -Dh=2160 -Dpasses=8 -Dorder=512,0,0,512 for timing. */
public final class FilmWalkTest {
    static final int W = Integer.getInteger("w", 619), H = Integer.getInteger("h", 535);
    static final int PASSES = Integer.getInteger("passes", 3);
    static final int BATCH = Integer.getInteger("batch", 1);

    static double render(int side) {
        if (side == 0) return NativeBridge.offlineRender(BATCH, 0, 0, W, H);
        double gpu = 0;
        for (int y = 0; y < H; y += side) for (int x = 0; x < W; x += side)
            gpu += NativeBridge.offlineRender(BATCH, x, y, Math.min(side, W - x), Math.min(side, H - y));
        return gpu;
    }

    static String digest(ByteBuffer[] planes) throws Exception {
        NativeBridge.offlineRead(planes[0], planes[1], planes[2], planes[3], planes[4]);
        int expect = Math.multiplyExact(PASSES, BATCH);
        if (NativeBridge.offlinePasses() != expect) throw new AssertionError("pass count");
        for (int i = 0; i < W * H; i++) {
            float weight = planes[0].getFloat(16 * i + 12);
            if (weight != expect) throw new AssertionError("weight " + weight + " at " + i + " instead of " + expect);
        }
        var md = MessageDigest.getInstance("SHA-256");
        var result = new StringBuilder();
        for (ByteBuffer plane : planes) {
            md.update(plane.duplicate().clear());
            result.append(HexFormat.of().formatHex(md.digest())).append(" ");
        }
        return result.toString();
    }

    static void compare(Path source, ByteBuffer[] planes) throws Exception {
        var s = SceneSnapshot.load(source);
        s.camera[13] = W / (float)H;
        if (Boolean.getBoolean("sensor")) {
            var program = dev.spectralgi.api.GraphicsProgram.compile("spectralgi 1\nsensor = value * .83\n");
            s.camera = program.apply(s.camera);
        }
        s.uploadOffline();
        var cfg = new OfflineSettings();
        cfg.seed = Integer.getInteger("seed", 5381);
        cfg.adaptive = false;
        cfg.manifold = Boolean.getBoolean("manifold");
        cfg.waterDispersion = Boolean.getBoolean("water");
        cfg.integrator = Boolean.getBoolean("branched") ? OfflineSettings.Integrator.BRANCHED : OfflineSettings.Integrator.PATH;
        if (cfg.integrator == OfflineSettings.Integrator.BRANCHED) {
            cfg.bsdfSplits = Integer.getInteger("branches", 2);
            cfg.splitDepth = Integer.getInteger("depth", 1);
        }
        if (Boolean.getBoolean("lens")) cfg.lens = new Lens(4, 2, 60, 6, 17, 1);
        float[] settings = cfg.toNative(s.cameraMedium);
        NativeBridge.offlineBegin(W, H, settings, s.camera, null, true);
        render(512);  // includes preparation of the first pass
        String ref = null;
        for (String item : System.getProperty("order", "512,0,157").split(",", -1)) {
            int side = Integer.parseInt(item);
            if (side < 0) throw new IllegalArgumentException(item);
            NativeBridge.offlineBegin(W, H, settings, s.camera, null, true);
            double[] samples = new double[PASSES];
            double gpu = 0;
            for (int i = 0; i < PASSES; i++) {
                long start = System.nanoTime();
                gpu += render(side);
                samples[i] = (System.nanoTime() - start) / 1e6;
            }
            String id = digest(planes);
            if (ref == null) {
                ref = id;
                System.out.println("PLANES " + id);
            } else if (!ref.equals(id)) throw new AssertionError("different planes at " + side + ": " + id);
            System.out.printf(Locale.ROOT, "TILES %s %s %dx%d batch %d side %d wall %.3f GPU %.3f ms times %s%n",
                    source.getFileName(), cfg.integrator, W, H, BATCH, side,
                    Arrays.stream(samples).average().orElseThrow(), gpu / PASSES, Arrays.toString(samples));
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || W < 1 || H < 1 || PASSES < 1 || BATCH < 1)
            throw new IllegalArgumentException("Supply a captured scene and positive dimensions and pass count");
        ByteBuffer[] planes = new ByteBuffer[5];
        Arrays.setAll(planes, i -> ByteBuffer.allocateDirect(Math.multiplyExact(16, Math.multiplyExact(W, H)))
                .order(ByteOrder.nativeOrder()));
        NativeBridge.load();
        try {
            for (String scene : args) compare(Path.of(scene), planes);
            System.out.println("PASS identical film and four auxiliary planes");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
