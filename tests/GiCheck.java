import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * ReSTIR GI (real-time flag 512) check: per-frame noise and bias of the raw radiance (SPECTRALGI_READ_SAMPLE=1 makes
 * readLinear return each frame's raw radiance), against a reference = mean of many frames without ReSTIR GI.
 * Scenes: room = closed room, sunlight through a 2x2 opening in the ceiling (indirect light everywhere else);
 *         lamps = closed room at night lit by two lamps in a side alcove (faces point into the room);
 *         open = sunlit floor with walls (mostly direct light), leaves = leaf walls and roofs.
 * A nonzero pan (amplitude in degrees) measures motion cost only. A fixed reference cannot follow the camera.
 * Reports per method the per-frame relative L1 error (ROI, all channels), the mean of the frames / reference per channel
 * and in 4x4 regions (including finite-sample variation), and the wall time per frame.
 * java --enable-native-access=ALL-UNNAMED -cp <jar> ['-Dscene=room'] ['-Dbounces=3'] ['-DrefFrames=4000']
 *   ['-Dframes=600'] ['-Dpan=0'] [-DroughDiffuse=true] GiCheck.java
 */
public final class GiCheck {
    static final int W = 320, H = 200;
    static final ByteBuffer linear = ByteBuffer.allocateDirect(W * H * 16).order(ByteOrder.nativeOrder());
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float x, float y, float z, float u) { q.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(.5f).putInt(-1); }
    // quad p0 + a s + b t; its front side is a x b
    static int quads;
    static void quad(ByteBuffer q, float[] p, float[] a, float[] b, int m, float u) {
        if ((m & 255) == 5 && !(a[1] * b[2] - a[2] * b[1] < 0))
            throw new AssertionError("Alcove lamps must face into the room (-X)");
        vertex(q, p[0], p[1], p[2], u);
        vertex(q, p[0] + a[0], p[1] + a[1], p[2] + a[2], u);
        vertex(q, p[0] + a[0] + b[0], p[1] + a[1] + b[1], p[2] + a[2] + b[2], u);
        vertex(q, p[0] + b[0], p[1] + b[1], p[2] + b[2], u);
        q.putInt(m); ++quads;
    }
    static String scene = System.getProperty("scene", "room");
    static float yaw;
    static float[] camera() {
        float[] c = new float[24];
        boolean open = scene.equals("open") || scene.equals("leaves");
        c[0] = open ? 0 : -5; c[1] = open ? 9 : 2.2f; c[2] = open ? -14 : -5;
        double a = Math.toRadians(yaw);
        float fx = open ? 0 : (float) Math.sin(a + .6), fy = open ? -.55f : -.08f, fz = open ? .835f : (float) Math.cos(a + .6);
        float n = (float) Math.sqrt(fx * fx + fy * fy + fz * fz); fx /= n; fy /= n; fz /= n;
        c[3] = fx; c[4] = fy; c[5] = fz;
        // Camera right = forward x world up. Flip the vertical axis if it points down.
        float rx = fz, rz = -fx; float rn = (float) Math.sqrt(rx * rx + rz * rz); rx /= rn; rz /= rn;
        c[6] = -rx; c[7] = 0; c[8] = -rz;
        c[9] = fy * c[8] - fz * c[7]; c[10] = fz * c[6] - fx * c[8]; c[11] = fx * c[7] - fy * c[6];
        if (c[10] < 0) { c[9] = -c[9]; c[10] = -c[10]; c[11] = -c[11]; }
        c[12] = .7f; c[13] = (float) W / H;
        boolean day = !scene.equals("lamps");
        if (day) { c[14] = .25f; c[15] = .93f; c[16] = .27f; c[17] = 1; c[18] = 10; }
        else { c[15] = 1; c[17] = 0; c[18] = -1; }
        c[23] = 100;
        if (Boolean.getBoolean("roughDiffuse")) {
            c = java.util.Arrays.copyOf(c, 128);
            c[32] = 65536;
        }
        return c;
    }
    static void build() {
        NativeBridge.reset();
        NativeBridge.origin(0, 0);
        ByteBuffer q = buffer(200 * 128);
        quads = 0;
        if (scene.equals("open") || scene.equals("leaves")) {
            // leaves: the walls are fancy-leaf faces (kind 4 + FOLIAGE, translucency .5 from the PBR atlas texel 0), so
            // ReSTIR GI reconnects to leaf vertices (light through and off the leaves onto the floor)
            boolean leaf = scene.equals("leaves");
            int wm = leaf ? 4 | 256 : 0; float wu = leaf ? .25f : .75f;
            quad(q, new float[]{-30, 0, -30}, new float[]{0, 0, 60}, new float[]{60, 0, 0}, 0, .75f);
            for (int w = 0; w < 6; ++w) {
                float x = -12 + 5 * w;
                quad(q, new float[]{x, 0, -6 + 2 * (w % 3)}, new float[]{0, 2.5f, 0}, new float[]{0, 0, 7}, wm, wu);
                quad(q, new float[]{x, 0, -6 + 2 * (w % 3)}, new float[]{0, 0, 7}, new float[]{0, 2.5f, 0}, wm, wu);
                if (leaf) quad(q, new float[]{x - 1, 2.5f, -6 + 2 * (w % 3)}, new float[]{0, 0, 7}, new float[]{2, 0, 0}, wm, wu);   // leaf roof
            }
        } else {
            float s = 8, hgt = 4;
            quad(q, new float[]{-s, 0, -s}, new float[]{0, 0, 2 * s}, new float[]{2 * s, 0, 0}, 0, .75f);      // floor (up)
            quad(q, new float[]{-s, 0, -s}, new float[]{2 * s, 0, 0}, new float[]{0, hgt, 0}, 0, .75f);         // wall z=-s (faces +z)
            quad(q, new float[]{-s, 0, s}, new float[]{0, hgt, 0}, new float[]{2 * s, 0, 0}, 0, .75f);          // wall z=+s (faces -z)
            quad(q, new float[]{-s, 0, -s}, new float[]{0, hgt, 0}, new float[]{0, 0, 2 * s}, 0, .75f);         // wall x=-s (faces +x)
            quad(q, new float[]{s, 0, -s}, new float[]{0, 0, 2 * s}, new float[]{0, hgt, 0}, 0, .75f);          // wall x=+s (faces -x)
            // ceiling (faces down) with a 2x2 opening at x 3..5, z 3..5 (room) or none (lamps)
            boolean hole = scene.equals("room");
            float h0 = 3, h1 = 5;
            if (hole) {
                quad(q, new float[]{-s, hgt, -s}, new float[]{2 * s, 0, 0}, new float[]{0, 0, h0 + s}, 0, .75f);
                quad(q, new float[]{-s, hgt, h1}, new float[]{2 * s, 0, 0}, new float[]{0, 0, s - h1}, 0, .75f);
                quad(q, new float[]{-s, hgt, h0}, new float[]{h0 + s, 0, 0}, new float[]{0, 0, h1 - h0}, 0, .75f);
                quad(q, new float[]{h1, hgt, h0}, new float[]{s - h1, 0, 0}, new float[]{0, 0, h1 - h0}, 0, .75f);
                // Only the opening sees the sky from inside.
            } else {
                quad(q, new float[]{-s, hgt, -s}, new float[]{2 * s, 0, 0}, new float[]{0, 0, 2 * s}, 0, .75f);
                // alcove wall hiding two lamps near the x=+s wall from the camera
                quad(q, new float[]{5.5f, 0, -2}, new float[]{0, 0, 4}, new float[]{0, 3, 0}, 0, .75f);           // faces -x
                quad(q, new float[]{5.5f, 0, -2}, new float[]{0, 3, 0}, new float[]{0, 0, 4}, 0, .75f);           // faces +x
                quad(q, new float[]{7.9f, 1.5f, -1.2f}, new float[]{0, 0, .5f}, new float[]{0, .5f, 0}, 5 | (160 << 8), .75f);   // lamp faces -x
                quad(q, new float[]{7.9f, 1.5f, .7f}, new float[]{0, 0, .5f}, new float[]{0, .5f, 0}, 5 | (160 << 8), .75f);
            }
            // a few blocks on the floor (contact shadows, small occluders)
            for (int i = 0; i < 4; ++i) {
                float x = -4 + 3 * i, z = -1 + (i % 2) * 2;
                quad(q, new float[]{x, 1, z}, new float[]{0, 0, 1}, new float[]{1, 0, 0}, 0, .75f);                // top
                quad(q, new float[]{x, 0, z}, new float[]{0, 1, 0}, new float[]{1, 0, 0}, 0, .75f);                // -z face
                quad(q, new float[]{x, 0, z + 1}, new float[]{1, 0, 0}, new float[]{0, 1, 0}, 0, .75f);            // +z face
                quad(q, new float[]{x, 0, z}, new float[]{0, 0, 1}, new float[]{0, 1, 0}, 0, .75f);                // -x face
                quad(q, new float[]{x + 1, 0, z}, new float[]{0, 1, 0}, new float[]{0, 0, 1}, 0, .75f);            // +x face
            }
        }
        q.flip(); NativeBridge.section(0, 0, 0, q, quads);
    }
    static double[] totals(double[] a, int x0, int y0, int x1, int y1) {
        double[] t = new double[3];
        for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x) for (int ch = 0; ch < 3; ++ch) t[ch] += a[4 * (y * W + x) + ch];
        for (double channel : t)
            if (!(channel > 0) || !Double.isFinite(channel))
                throw new AssertionError("Empty or invalid RGB region at " + x0 + ", " + y0 + " (" + channel + ")");
        return t;
    }
    static int edge(int size, int index) {
        // The 150-pixel-high crop is not divisible by four. Round shared edges, not tile sizes.
        return size / 8 + index * (size - 2 * (size / 8)) / 4;
    }
    static double relL1(float[] a, double[] ref) {
        double d = 0, s = 0;
        for (int y = H / 8; y < H - H / 8; ++y) for (int x = W / 8; x < W - W / 8; ++x) for (int ch = 0; ch < 3; ++ch) {
            int i = 4 * (y * W + x) + ch; d += Math.abs(a[i] - ref[i]); s += ref[i];
        }
        return d / s;
    }
    static void one(float[] c, int flags, int bounces, float[] out) {
        NativeBridge.render(0, W, H, c, flags, bounces, 0);
        NativeBridge.readLinear(linear);
        linear.asFloatBuffer().get(out);
    }
    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        if (!"1".equals(System.getenv("SPECTRALGI_READ_SAMPLE")))
            throw new IllegalStateException("Set SPECTRALGI_READ_SAMPLE=1 to read raw radiance");
        if (!java.util.Set.of("room", "lamps", "open", "leaves").contains(scene))
            throw new IllegalArgumentException("Unknown test scene: " + scene);
        int refFrames = Integer.getInteger("refFrames", 4000), frames = Integer.getInteger("frames", 600);
        int bounces = Integer.getInteger("bounces", 3);
        float pan = Float.parseFloat(System.getProperty("pan", "0"));
        if (frames <= 32 || refFrames < 1 || !Float.isFinite(pan))
            throw new IllegalArgumentException("Need frames > 32, refFrames > 0 and a finite pan");
        int base = 1 | 256 | (Boolean.getBoolean("photons") ? 2 : 0) | (Boolean.getBoolean("nrc") ? 128 : 0);
        NativeBridge.load();
        try {
            boolean leafScene = scene.equals("leaves");
            ByteBuffer white = buffer(8); white.putInt(leafScene ? 0xff3a8a4a : 0x00ffffff).putInt(0xffbbbbbb).flip();
            NativeBridge.atlas(2, 1, white);
            if (leafScene) {
                // texel 0: leaf (rough, f0 .04, translucency .5 = b 255), texel 1: rough dielectric
                ByteBuffer s = buffer(8), nm = buffer(8);
                s.putInt(0xffff0a00).putInt(0xff000a00).flip(); nm.putInt(0xffff8080).putInt(0xffff8080).flip();
                NativeBridge.pbrAtlas(2, 1, s, nm);
            }
            build();
            float[] c = camera();
            float[] o = new float[W * H * 4];
            double[] ref = new double[o.length];
            double[] refT = null;
            if (pan == 0) {
                for (int f = 0; f < refFrames; ++f) {
                    one(c, base, bounces, o);
                    for (int i = 0; i < ref.length; ++i) ref[i] += o[i];
                }
                for (int i = 0; i < ref.length; ++i) ref[i] /= refFrames;
                refT = totals(ref, W / 8, H / 8, W - W / 8, H - H / 8);
                System.out.printf("Reference %d frames, mean green %.10g%n", refFrames,
                        refT[1] / ((edge(W, 4) - edge(W, 0)) * (edge(H, 4) - edge(H, 0))));
            }
            String[] names = {"baseline (ReSTIR DI)", "ReSTIR DI + GI"};
            for (int method = 0; method < 2; ++method) {
                int flags = base | (method == 1 ? 512 : 0);
                build();
                yaw = 0;
                double[] mean = new double[o.length]; double rm = 0; int n = 0;
                long t0 = 0, spikes = 0;
                double[] clamped = new double[o.length];
                for (int f = 0; f < frames; ++f) {
                    if (f == 32) t0 = System.nanoTime();
                    if (pan != 0) { yaw = (float) (pan * Math.sin(f * .05)); c = camera(); }
                    one(c, flags, bounces, o);
                    if (f < 32) continue;
                    ++n;
                    if (pan != 0) continue;
                    rm += relL1(o, ref);
                    for (int i = 0; i < mean.length; ++i) {
                        mean[i] += o[i];
                        // Whole image outlier count. The clamped mean, like the raw ratio, only uses the crop.
                        if ((i & 3) != 3 && o[i] > 20 * ref[i] + 1e-3f) { ++spikes; clamped[i] += 20 * ref[i]; } else clamped[i] += o[i];
                    }
                }
                double ms = (System.nanoTime() - t0) * 1e-6 / n;
                if (pan != 0) {
                    System.out.printf("%-22s moving camera, %d frames, %.2f ms/frame (wall)%n", names[method], n, ms);
                    continue;
                }
                for (int i = 0; i < clamped.length; ++i) clamped[i] /= n;
                double[] tc = totals(clamped, W / 8, H / 8, W - W / 8, H - H / 8);
                System.out.printf("   outliers (>20x reference + 0.001) per frame %.1f; mean with them clamped / reference %.4f%n", spikes / (double) n,
                        (tc[0] + tc[1] + tc[2]) / (refT[0] + refT[1] + refT[2]));
                for (int i = 0; i < mean.length; ++i) mean[i] /= n;
                double[] t = totals(mean, W / 8, H / 8, W - W / 8, H - H / 8);
                double lo = Double.POSITIVE_INFINITY, hi = 0;
                for (int ry = 0; ry < 4; ++ry) for (int rx = 0; rx < 4; ++rx) {
                    int x0 = edge(W, rx), x1 = edge(W, rx + 1), y0 = edge(H, ry), y1 = edge(H, ry + 1);
                    double[] a = totals(mean, x0, y0, x1, y1), b = totals(ref, x0, y0, x1, y1);
                    double r = (a[0] + a[1] + a[2]) / (b[0] + b[1] + b[2]);
                    lo = Math.min(lo, r); hi = Math.max(hi, r);
                }
                System.out.printf("%-22s per-frame rel. L1 %.4f; mean of %d / reference r %.4f g %.4f b %.4f, 4x4 regions %.4f..%.4f; %.2f ms/frame (wall)%n",
                        names[method], rm / n, n, t[0] / refT[0], t[1] / refT[1], t[2] / refT[2], lo, hi, ms);
            }
        } finally { NativeBridge.close(); }
    }
}
