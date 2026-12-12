import dev.spectralgi.*;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;

/**
 * Renders one real snapshot with several integrators using the settings of a queue job file (so dispersion, manifold,
 * volumes, filter are exactly the user's), and compares raw beauty.exr region means (4 x 3 grid + whole image, per
 * channel) against the first job. Extra EXRs (other resolutions) can be compared too: regions are fractions of the image.
 * Run from a scratch directory:
 *   java -cp <jar> '-Djob=<file.job>' '-Djobs=PATH:60,BRANCHED:60,BDPT:60' ['-Dw=640' '-Dh=360']
 *        ['-Dextra=<beauty.exr>@<w>x<h>,...'] ['-Dset=key=value;key=value'] SceneCompare.java
 */
public final class SceneCompare {
    static final int GX = 4, GY = 3;

    static double[][] regions(Path exr, int w, int h) throws Exception {
        byte[] all = Files.readAllBytes(exr);
        long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
        if (w < GX || h < GY || first <= 0) throw new IllegalArgumentException("Invalid image size for " + exr);
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        double[][] s = new double[GX * GY + 1][3]; int[] n = new int[GX * GY + 1];
        for (int y = 0; y < h; ++y) {
            int base = (int)(first + y * rowBytes + 8);
            if (b.getInt(base - 8) != y || b.getInt(base - 4) != 12 * w)
                throw new IllegalArgumentException("Expected uncompressed FLOAT B/G/R scanlines: " + exr);
            int ry = Math.min(GY - 1, y * GY / h);
            for (int x = 0; x < w; ++x) {
                int r = ry * GX + Math.min(GX - 1, x * GX / w);
                float bl = b.getFloat(base + 4 * x), g = b.getFloat(base + 4 * (w + x)), rd = b.getFloat(base + 4 * (2 * w + x));
                if (!Float.isFinite(bl) || !Float.isFinite(g) || !Float.isFinite(rd))
                    throw new AssertionError("Non-finite pixel at " + x + "," + y + " in " + exr);
                for (int k : new int[]{r, GX * GY}) { s[k][0] += rd; s[k][1] += g; s[k][2] += bl; n[k]++; }
            }
        }
        for (int k = 0; k <= GX * GY; ++k) for (int c = 0; c < 3; ++c) s[k][c] /= Math.max(1, n[k]);
        return s;
    }

    static void print(String name, double[][] r, double[][] ref) {
        StringBuilder sb = new StringBuilder(String.format("%-22s all %.4f/%.4f/%.4f", name, r[GX * GY][0], r[GX * GY][1], r[GX * GY][2]));
        if (ref != null) {
            sb.append(String.format("  ratio %.3f %.3f %.3f  regions(lum):", r[GX * GY][0] / ref[GX * GY][0], r[GX * GY][1] / ref[GX * GY][1], r[GX * GY][2] / ref[GX * GY][2]));
            for (int k = 0; k < GX * GY; ++k) {
                double a = .2126 * r[k][0] + .7152 * r[k][1] + .0722 * r[k][2], b = .2126 * ref[k][0] + .7152 * ref[k][1] + .0722 * ref[k][2];
                sb.append(String.format(" %.2f", a / Math.max(1e-12, b)));
            }
        }
        System.out.println(sb);
    }

    public static void main(String[] a) throws Exception {
        Properties base = new Properties();
        boolean renderJobs = !System.getProperty("jobs", "").equals("none");
        if (renderJobs) try (Reader in = Files.newBufferedReader(Path.of(System.getProperty("job")))) { base.load(in); }
        Path scene = renderJobs && System.getProperty("scene")==null ? Path.of(System.getProperty("game", "")).resolve(base.getProperty("scene").replace("\\\\", "\\")) : null;
        if (System.getProperty("scene") != null) scene = Path.of(System.getProperty("scene"));
        int w = Integer.getInteger("w", 640), h = Integer.getInteger("h", 360);
        double[][] ref = null;
        if (!System.getProperty("jobs", "").equals("none")) NativeBridge.load();
        try {
            for (String spec : System.getProperty("jobs", "PATH:30").split(",")) {
                if (spec.equals("none")) break;
                String[] f = spec.split(":");
                Properties p = (Properties)base.clone();
                p.setProperty("integrator", f[0]); p.setProperty("devices", f.length > 2 ? f[2] : "GPU");
                p.setProperty("timeLimit", f[1]); p.setProperty("samples", "0"); p.setProperty("noiseThreshold", "0");
                p.setProperty("width", "" + w); p.setProperty("height", "" + h); p.setProperty("denoiser", "NONE");
                for (String kv : System.getProperty("set", "").split(";")) if (kv.contains("=")) p.setProperty(kv.substring(0, kv.indexOf('=')), kv.substring(kv.indexOf('=') + 1));
                RenderQueue.Job job = new RenderQueue.Job();
                job.id = "cmp-" + spec.replace(':', '-').toLowerCase(); job.scene = scene; job.settings = OfflineSettings.load(p);
                long t0 = System.nanoTime();
                RenderQueue.renderPhoto(job);
                if ("ADAPTIVE".equals(p.getProperty("mode")) && "GPU".equals(p.getProperty("devices"))
                        && (NativeBridge.offlinePasses() < 1 || NativeBridge.offlinePasses() != job.samples))
                    throw new AssertionError("Adaptive reported " + job.samples + " iterations, accumulated " + NativeBridge.offlinePasses());
                double[][] r = regions(Path.of("spectralgi/renders/" + job.id + "/beauty.exr"), w, h);
                double[] mean = r[GX * GY];
                if (!(mean[0] > 0 || mean[1] > 0 || mean[2] > 0))
                    throw new AssertionError(spec + ": empty comparison image");
                if (ref == null) ref = r;
                print(String.format("%s %d it %.0fs", spec, job.samples, (System.nanoTime() - t0) * 1e-9), r, ref);
            }
        } finally { if (!System.getProperty("jobs", "").equals("none")) { NativeBridge.offlineClose(); NativeBridge.close(); } }
        for (String e : System.getProperty("extra", "").split(",")) {
            if (!e.contains("@")) continue;
            String[] f = e.split("@"); String[] d = f[1].split("x");
            double[][] r = regions(Path.of(f[0]), Integer.parseInt(d[0]), Integer.parseInt(d[1]));
            if (ref == null) ref = r;
            print(Path.of(f[0]).getFileName().toString(), r, ref);
        }
    }
}
