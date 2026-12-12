import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Adaptive integrator against plain PT: bias (ROI mean per channel vs a long PT reference) and equal-time noise
 * (median per-pixel relative standard error from the estimator's own moments).
 * Scenes (-Dscene): pool (sunlit wavy water over a floor, -Dunder=true camera under water, -Ddisp=true for water dispersion), room (closed room lit
 * only through a 2x2 skylight: indirect light).
 * Runs (-Druns, comma list): PT, BPT, VCM, AC (Adaptive, consistent), AU (Adaptive, unbiased). -Dms per run, the
 * reference gets -Dref ms (default 4x). Use -DrefBatches to fix the reference workload across
 * processes (each PT batch is four samples). -DrefSeed defaults to 4789, -Dseed to 7.
 */
public final class AdaptiveTest {
    static final int W = 160, H = 100;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void vertex(ByteBuffer q, float[] p) { q.putFloat(p[0]).putFloat(p[1]).putFloat(p[2]).putFloat(.5f).putFloat(.5f).putInt(-1); }
    /** Quad p0..p3; the normal is (p1-p0) x (p2-p0). */
    static void quad(ByteBuffer q, float[] a, float[] b, float[] c, float[] d, int m) { vertex(q, a); vertex(q, b); vertex(q, c); vertex(q, d); q.putInt(m); }
    static float[] v(float x, float y, float z) { return new float[]{x, y, z}; }
    static void sheetUp(ByteBuffer q, float x0, float x1, float y, float z0, float z1, int m) { quad(q, v(x0, y, z0), v(x0, y, z1), v(x1, y, z1), v(x1, y, z0), m); }
    static void sheetDown(ByteBuffer q, float x0, float x1, float y, float z0, float z1, int m) { quad(q, v(x0, y, z0), v(x1, y, z0), v(x1, y, z1), v(x0, y, z1), m); }

    static double lumOf(float[] img, int i) { return (.2126 * img[i] + .7152 * img[i + 1] + .0722 * img[i + 2]) / img[i + 3]; }

    public static void main(String[] a) throws Exception {
        String scene = System.getProperty("scene", "room");
        boolean under = Boolean.getBoolean("under");
        if (!scene.equals("pool") && !scene.equals("room")) throw new IllegalArgumentException("Unknown scene: " + scene);
        if (under && !scene.equals("pool")) throw new IllegalArgumentException("Only the pool has an underwater camera");
        int ms = Integer.getInteger("ms", 20000), refMs = Integer.getInteger("ref", 4 * ms);
        int refSeed = Integer.getInteger("refSeed", 4789), seed = Integer.getInteger("seed", 7);
        int refBatches = Integer.getInteger("refBatches", 0);
        if (refBatches < 0 || ms < 1 || (refBatches == 0 && refMs < 1)) throw new IllegalArgumentException("Invalid run budget");
        if (refSeed < 0 || seed < 0 || (float)refSeed == (float)seed)
            throw new IllegalArgumentException("Reference and candidate must use distinct non-negative seeds");
        System.out.printf("Reference seed %d, candidate seed %d, fixed reference batches %d%n", refSeed, seed, refBatches);
        NativeBridge.load();
        try {
            ByteBuffer atlas = buffer(12); atlas.putInt(0x00ffffff).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            ByteBuffer q = buffer(100 * 16);
            int count;
            float[] c = new float[32];
            if (scene.equals("pool")) {
                sheetUp(q, -40, 40, 0, -40, 40, 0);
                sheetUp(q, -40, 40, 2, -40, 40, 3);
                count = 2;
                c[0] = 0; c[1] = under ? 1.4f : 4f; c[3] = 0; c[4] = -.96f; c[5] = -.28f; c[6] = 1; c[9] = 0; c[10] = -.28f; c[11] = .96f;
            } else {
                // room x,z in [-5,5], y in [0,4]; ceiling with a 2x2 hole at x,z in [-1,1]
                sheetUp(q, -5, 5, 0, -5, 5, 0);                                   // floor (up)
                sheetDown(q, -5, 5, 4, -5, -1, 0); sheetDown(q, -5, 5, 4, 1, 5, 0);  // ceiling strips (down)
                sheetDown(q, -5, -1, 4, -1, 1, 0); sheetDown(q, 1, 5, 4, -1, 1, 0);
                quad(q, v(-5, 0, -5), v(-5, 4, -5), v(-5, 4, 5), v(-5, 0, 5), 0);  // x = -5 wall, normal +x
                quad(q, v(5, 0, -5), v(5, 0, 5), v(5, 4, 5), v(5, 4, -5), 0);      // x = 5, normal -x
                quad(q, v(-5, 0, -5), v(5, 0, -5), v(5, 4, -5), v(-5, 4, -5), 0);  // z = -5, normal +z
                quad(q, v(-5, 0, 5), v(-5, 4, 5), v(5, 4, 5), v(5, 0, 5), 0);      // z = 5, normal -z
                sheetUp(q, -5, 5, 4.01f, -5, -1, 0); sheetUp(q, -5, 5, 4.01f, 1, 5, 0); // roof top faces (up)
                sheetUp(q, -5, -1, 4.01f, -1, 1, 0); sheetUp(q, 1, 5, 4.01f, -1, 1, 0);
                count = 13;
                // camera in a corner looking across the room, away from the sun patch
                c[0] = -4f; c[1] = 2.2f; c[2] = -4f;
                float fx = .62f, fy = -.30f, fz = .72f; float l = (float)Math.sqrt(fx * fx + fy * fy + fz * fz); fx /= l; fy /= l; fz /= l;
                c[3] = fx; c[4] = fy; c[5] = fz;
                float rx = fz, rz = -fx; float rl = (float)Math.sqrt(rx * rx + rz * rz); rx /= rl; rz /= rl;  // right = fwd x up(0,1,0)... horizontal
                c[6] = -rx; c[7] = 0; c[8] = -rz;
                c[9] = c[7] * fz - c[8] * fy; c[10] = c[8] * fx - c[6] * fz; c[11] = c[6] * fy - c[7] * fx;   // up = right x fwd
                if (c[10] < 0) { c[6] = -c[6]; c[8] = -c[8]; c[9] = -c[9]; c[10] = -c[10]; c[11] = -c[11]; }
            }
            q.flip();
            c[12] = .6f; c[13] = (float)W / H; c[14] = .35f; c[15] = .92f; c[16] = .17f; c[17] = 1f; c[18] = 10; c[23] = 100;
            if (under) c[19] = 1;
            NativeBridge.offlineAtlas(3, 1, atlas);
            NativeBridge.offlineSection(0, 0, 0, q, count);
            double[] ref = null; float[] refImg = null;
            for (String run : ("REF," + System.getProperty("runs", "PT,BPT,VCM,AC,AU")).split(",")) {
                String refKind = System.getProperty("reference", "PT");
                String kind = run.equals("REF") ? refKind : run;
                int id = switch (kind) {
                    case "PT" -> 0; case "BPT" -> 2; case "VCM" -> 3;
                    case "AU", "AC", "GPT", "GBPT", "GVCM", "GPTN" -> 7;
                    default -> throw new IllegalArgumentException("Unknown estimator: " + kind);
                };
                float merging = switch (kind) { case "AC" -> 1; case "GPT" -> 2; case "GBPT" -> 3; case "GVCM" -> 4; case "GPTN" -> 5; default -> 0; };
                float[] s = {0, 3, 1, 1, 0, 8, 0, 0, Boolean.parseBoolean(System.getProperty("vol", "true")) ? 1 : 0, 1, 0, 0, 1, 0, .012f, .5f, 0, 7, id, .1f, .75f, .3f, 0, under ? 3 : 0, 0, merging};
                // Sharing the PT prefix makes a short PT run look artificially close to its own reference.
                s[7] = Boolean.getBoolean("disp") ? 1 : 0;
                s[17] = run.equals("REF") ? refSeed : seed;
                NativeBridge.offlineBegin(W, H, s, c, null, true);
                long t0 = System.nanoTime(); int it = 0;
                long budget = run.equals("REF") ? refMs : ms;
                int fixed = run.equals("REF") ? refBatches : 0;
                while (fixed > 0 ? it < fixed : (System.nanoTime() - t0) / 1e6 < budget) {
                    NativeBridge.offlineRender(id == 0 ? 4 : 1, 0, 0, W, H);
                    ++it;
                }
                ByteBuffer b = buffer(W * H * 16), sq = buffer(W * H * 16); NativeBridge.offlineRead(b, sq, null, null, null);
                float[] img = new float[W * H * 4], m2 = new float[W * H * 4]; b.asFloatBuffer().get(img); sq.asFloatBuffer().get(m2);
                if (id == 7) {
                    int passes = NativeBridge.offlinePasses();
                    for (int i = 3; i < img.length; i += 4)
                        if (img[i] != passes || m2[i] != passes)
                            throw new AssertionError(run + ": expected one estimate per image iteration at pixel " + i / 4);
                }
                double[] r = new double[3]; int n = 0;
                double[] rel = new double[W * H]; int nr = 0;
                for (int y = H / 6; y < H - H / 6; y++) for (int x = W / 6; x < W - W / 6; x++, ++n) {
                    int i = 4 * (y * W + x); double cnt = img[i + 3], k = m2[i + 3];
                    if (!(cnt > 0 && k >= 2 && Double.isFinite(cnt) && Double.isFinite(k)))
                        throw new AssertionError(run + ": insufficient image samples for variance");
                    double lum = 0, var = 0;
                    for (int ch = 0; ch < 3; ++ch) {
                        if (!Float.isFinite(img[i + ch]) || !Float.isFinite(m2[i + ch]) || m2[i + ch] < 0)
                            throw new AssertionError(run + ": invalid image or second moment at " + x + "," + y);
                        double mean = img[i + ch] / cnt; r[ch] += mean;
                        double wgt = ch == 0 ? .2126 : ch == 1 ? .7152 : .0722;
                        lum += wgt * mean; var += wgt * Math.max(0, m2[i + ch] / k - mean * mean) / (k - 1);
                    }
                    rel[nr++] = Math.sqrt(var) / Math.max(1e-6, Math.abs(lum));
                }
                for (int ch = 0; ch < 3; ++ch) r[ch] /= n;
                java.util.Arrays.sort(rel, 0, nr);
                if (ref == null) { ref = r; refImg = img.clone(); }
                // relative MSE against the reference (luminance, floor 5% of the reference mean), whole ROI
                double refMean = 0; int rn = 0;
                for (int y = H / 6; y < H - H / 6; y++) for (int x = W / 6; x < W - W / 6; x++, ++rn) { int i = 4 * (y * W + x); refMean += lumOf(refImg, i); }
                refMean /= rn;
                double rmse = 0;
                for (int y = H / 6; y < H - H / 6; y++) for (int x = W / 6; x < W - W / 6; x++) {
                    int i = 4 * (y * W + x); double a2 = lumOf(img, i), b2 = lumOf(refImg, i);
                    rmse += (a2 - b2) * (a2 - b2) / (b2 * b2 + .0025 * refMean * refMean);
                }
                rmse /= rn;
                if (!Double.isFinite(rmse) || ref[0] == 0 || ref[1] == 0 || ref[2] == 0)
                    throw new AssertionError(run + ": undefined error or reference ratio");
                System.out.printf("%-4s %6d it  rgb %.4f %.4f %.4f  ratio %.4f %.4f %.4f  median rel.err/pixel %.4f  relMSE vs ref %.5f%n", run, it,
                        r[0], r[1], r[2], r[0] / ref[0], r[1] / ref[1], r[2] / ref[2], rel[nr / 2], rmse);
                if (id == 7) System.out.println("     " + NativeBridge.offlineAdaptive());
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
