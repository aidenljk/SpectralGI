import dev.spectralgi.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/**
 * Headless check of the entity QA photos (no game classes): the .sgscene files of -Dspectralgi.qaEntities hold an
 * entity section (key y >= 4096) with mob/player quads (kind 4) on the appended atlas region and, with the torch,
 * emissive quads (kind 5); both are rendered through the production queue path (RenderQueue.renderPhoto) and the
 * brightness of the lower half of the image (the floor in front of the player) is compared.
 * Run from a scratch directory: java -cp <jar> EntityQaCheck.java <game dir>   ['-Dintegrator=PATH'] ['-Dspp=64']
 */
public final class EntityQaCheck {
    record Info(int version, int atlasW, int atlasH, int uvRows, int hdriW, int entityQuads, int emissive, int cutout, int entityKeyY, int sections) {}

    static Info inspect(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file), 1 << 16)))) {
            in.readInt(); int version = in.readInt();
            in.readDouble(); in.readDouble(); in.readFloat(); in.readInt(); in.readInt();
            for (int i = 0; i < 32; ++i) in.readFloat();
            if (version >= 2) in.readInt();
            int uvRows = 0, hw = 0;
            if (version >= 3) { uvRows = in.readInt(); hw = in.readInt(); int hh = in.readInt(); for (long i = 0; i < 3L * hw * hh; ++i) in.readFloat(); }
            int aw = in.readInt(), ah = in.readInt(); skip(in);
            in.readInt(); in.readInt(); skip(in); in.readInt(); in.readInt(); skip(in);
            int n = in.readInt(), quads = 0, emissive = 0, cutout = 0, ky = 0;
            for (int s = 0; s < n; ++s) {
                in.readInt(); int y = in.readInt(); in.readInt(); int count = in.readInt();
                int len = in.readInt(); byte[] b = new byte[len]; in.readFully(b);
                if (y < 4096) continue;
                ky = y; quads += count;
                ByteBuffer q = ByteBuffer.wrap(b).order(ByteOrder.nativeOrder());
                for (int i = 0; i < count; ++i) { int kind = q.getInt(i * 100 + 96) & 255; if (kind == 5) ++emissive; else if (kind == 4) ++cutout; }
            }
            return new Info(version, aw, ah, uvRows, hw, quads, emissive, cutout, ky, n);
        }
    }
    static void skip(DataInputStream in) throws IOException { int n = in.readInt(); if (n > 0) in.skipNBytes(n); }

    /** Lower-half mean luminance of a beauty.exr written by ExrWriter (uncompressed float B, G, R scanlines). */
    static double lowerHalf(Path exr, int w, int h) throws IOException {
        byte[] all = Files.readAllBytes(exr);
        long rowBytes = 8L + 12L * w, first = all.length - rowBytes * h;
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        double sum = 0; int n = 0;
        for (int y = h / 2; y < h; ++y) {                       // EXR rows top first: the lower half of the image
            int base = (int)(first + y * rowBytes + 8);
            for (int x = w / 4; x < 3 * w / 4; ++x) {
                float bl = b.getFloat(base + 4 * x), g = b.getFloat(base + 4 * (w + x)), r = b.getFloat(base + 4 * (2 * w + x));
                sum += .2126 * r + .7152 * g + .0722 * bl; ++n;
            }
        }
        return sum / n;
    }

    public static void main(String[] a) throws Exception {
        Path game = Path.of(a.length > 0 ? a[0] : "../qa-review3/game");
        List<Path> scenes;
        try (var s = Files.list(game.resolve("spectralgi/scenes"))) { scenes = s.filter(p -> p.toString().endsWith(".sgscene")).sorted().toList(); }
        if (scenes.size() < 2) throw new IllegalStateException("expected the two QA photos in " + game);
        Path without = scenes.get(scenes.size() - 2), with = scenes.get(scenes.size() - 1);
        for (Path p : List.of(without, with)) System.out.println(p.getFileName() + " " + inspect(p));
        NativeBridge.load();
        double[] lum = new double[2];
        try {
            int k = 0;
            for (Path p : List.of(without, with)) {
                RenderQueue.Job job = new RenderQueue.Job();
                Properties props = new Properties();
                props.setProperty("width", "640"); props.setProperty("height", "400"); props.setProperty("strict", "true");
                props.setProperty("samples", "" + Integer.getInteger("spp", 64)); props.setProperty("denoiser", "NONE");
                props.setProperty("integrator", System.getProperty("integrator", "PATH"));
                props.setProperty("devices", System.getProperty("devices", "GPU"));
                if (System.getProperty("seconds") != null) { props.setProperty("samples", "0"); props.setProperty("timeLimit", System.getProperty("seconds")); }
                job.id = "entityqa-" + k; job.scene = p; job.settings = OfflineSettings.load(props);
                long t0 = System.nanoTime();
                RenderQueue.renderPhoto(job);
                lum[k] = lowerHalf(Path.of("spectralgi/renders/" + job.id + "/beauty.exr"), 640, 400);
                System.out.printf("%s rendered in %.1f s: lower-half luminance %.5f%n", job.id, (System.nanoTime() - t0) * 1e-9, lum[k]);
                ++k;
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
        System.out.printf("floor in front of the player: with torch / without %.3f%n", lum[1] / lum[0]);
    }
}
