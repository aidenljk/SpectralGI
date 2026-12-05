package promo;

import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

/**
 * Promo tool (not part of SpectralGI): runs finished offline renders through SpectralGI's own offline shader pack
 * post-process (ShaderPost.processImage, the same call RenderQueue's post hook makes for final-post.png) for several packs,
 * from the title screen, then quits.
 *   -Dpromo.post=<list file>   lines: <denoised.exr>|<w>|<h>|<exposure>|<output prefix>[|<scene.sgscene>]
 *                              (depth.exr next to the image and the scene's camera give the pack its depth buffer and
 *                              its sun / time uniforms, as RenderQueue's post hook does)
 *   -Dpromo.packs=<pack,pack>  file names in <game>/shaderpacks
 * Output: <prefix>-<pack id>.png. Log: <list file>.log
 */
public final class PackPost implements net.fabricmc.api.ClientModInitializer {
    @Override public void onInitializeClient() {
        String list = System.getProperty("promo.post");
        if (list == null) return;
        Thread t = new Thread(() -> run(Path.of(list)), "promo pack post");
        t.setDaemon(true);
        t.start();
    }

    private static void log(Path f, String s) {
        System.out.println("PROMO POST: " + s);
        try { Files.writeString(f, s + System.lineSeparator(), java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); } catch (Exception ignored) {}
    }

    private static Object client() {
        for (String[] n : new String[][]{{"net.minecraft.class_310", "method_1551"}, {"net.minecraft.client.MinecraftClient", "getInstance"}}) {
            try { return Class.forName(n[0], false, PackPost.class.getClassLoader()).getMethod(n[1]).invoke(null); }
            catch (Throwable ignored) {}
        }
        return null;
    }

    private static Object screen(Object c) {
        for (String n : new String[]{"field_1755", "currentScreen"}) {
            try { Field f = c.getClass().getField(n); return f.get(c); } catch (Throwable ignored) {}
            try { Field f = c.getClass().getDeclaredField(n); f.setAccessible(true); return f.get(c); } catch (Throwable ignored) {}
        }
        return null;
    }

    static String packId(String pack) {
        String p = pack.toLowerCase();
        if (p.startsWith("bsl")) return "bsl";
        if (p.startsWith("complementary")) return "complementary";
        return p.replaceAll("\\.zip$", "").replaceAll("[^a-z0-9]+", "-");
    }

    private static void run(Path list) {
        Path logf = Path.of(list + ".log");
        int ok = 0, failed = 0;
        try {
            log(logf, "start");
            Object c = null;
            long deadline = System.currentTimeMillis() + 600_000;
            while (System.currentTimeMillis() < deadline) {
                c = client();
                if (c != null && screen(c) != null) break;
                Thread.sleep(500);
            }
            if (c == null) { log(logf, "no client"); return; }
            Thread.sleep(8000);   // let the title screen settle (resource reload, first frames)
            Executor ex = (Executor) c;
            Class<?> sp = Class.forName("dev.spectralgi.ShaderPost", true, PackPost.class.getClassLoader());
            Method process = sp.getDeclaredMethod("processImage", float[].class, int.class, int.class, String.class, float[].class, float[].class);
            process.setAccessible(true);
            String[] packs = System.getProperty("promo.packs", "").split(",");
            for (String line : Files.readAllLines(list)) {
                if (line.isBlank()) continue;
                String[] a = line.trim().split("\\|");
                int w = Integer.parseInt(a[1]), h = Integer.parseInt(a[2]);
                float e = Float.parseFloat(a[3]);
                float[] rgb = readExr(Path.of(a[0]), w, h, e);
                // the render's depth AOV (grey EXR: view depth in blocks, 0 = sky) and the snapshot's camera block
                Path depthFile = Path.of(a[0]).resolveSibling("depth.exr");
                float[] depth = null;
                if (Files.isRegularFile(depthFile)) {
                    float[] d3 = readExr(depthFile, w, h, 1f);
                    depth = new float[w * h];
                    for (int i = 0; i < w * h; ++i) depth[i] = d3[3 * i];
                }
                float[] camera = null;
                if (a.length > 5 && !a[5].isBlank()) {
                    Class<?> ss = Class.forName("dev.spectralgi.SceneSnapshot", true, PackPost.class.getClassLoader());
                    Method load = ss.getDeclaredMethod("load", Path.class); load.setAccessible(true);
                    Object scene = load.invoke(null, Path.of(a[5]));
                    Field cf = ss.getDeclaredField("camera"); cf.setAccessible(true);
                    camera = (float[]) cf.get(scene);
                }
                final float[] depthF = depth, cameraF = camera;
                log(logf, a[0] + ": depth " + (depth != null) + ", camera " + (camera != null));
                for (String pack : packs) {
                    if (pack.isBlank()) continue;
                    Path out = Path.of(a[4] + "-" + packId(pack) + ".png");
                    CompletableFuture<String> f = new CompletableFuture<>();
                    ex.execute(() -> {
                        try {
                            int[] px = (int[]) process.invoke(null, rgb.clone(), w, h, pack, depthF, cameraF);
                            if (px == null) { f.complete("nothing to run"); return; }
                            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                            img.setRGB(0, 0, w, h, px, 0, w);
                            ImageIO.write(img, "png", out.toFile());
                            f.complete("ok");
                        } catch (Throwable t) {
                            Throwable r = t.getCause() != null ? t.getCause() : t;
                            f.complete("failed: " + r);
                        }
                    });
                    String r = f.get(5, TimeUnit.MINUTES);
                    if (r.equals("ok")) ++ok; else ++failed;
                    log(logf, pack + " " + a[0] + " -> " + out + " : " + r);
                }
            }
        } catch (Throwable t) {
            ++failed;
            log(logf, "error: " + t);
        } finally {
            log(logf, "done ok=" + ok + " failed=" + failed);
            Object c = client();
            boolean stopped = false;
            if (c != null) for (String n : new String[]{"method_1592", "scheduleStop"}) {
                try {
                    Method m = c.getClass().getMethod(n);
                    Object cc = c;
                    ((Executor) c).execute(() -> { try { m.invoke(cc); } catch (Throwable ignored) {} });
                    stopped = true; break;
                } catch (Throwable ignored) {}
            }
            try { Thread.sleep(stopped ? 30_000 : 1000); } catch (InterruptedException ignored) {}
            Runtime.getRuntime().halt(failed == 0 ? 0 : 3);
        }
    }

    /** ExrWriter layout (as work/diag/ExrView.java reads it): rows top-down, channels B G R planar, 32-bit float.
     *  Returns linear RGB times the exposure in renderer row order (bottom-up), like RenderQueue.displayLinear. */
    static float[] readExr(Path p, int w, int h, float exposure) throws Exception {
        byte[] all = Files.readAllBytes(p);
        long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[3 * w * h];
        for (int y = 0; y < h; ++y) {
            int base = (int) (first + y * rowBytes + 8);
            for (int x = 0; x < w; ++x) {
                int i = 3 * ((h - 1 - y) * w + x);
                out[i] = Math.max(0, b.getFloat(base + 4 * (2 * w + x))) * exposure;
                out[i + 1] = Math.max(0, b.getFloat(base + 4 * (w + x))) * exposure;
                out[i + 2] = Math.max(0, b.getFloat(base + 4 * x)) * exposure;
            }
        }
        return out;
    }
}
