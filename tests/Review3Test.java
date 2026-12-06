import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Review-3 integration checks on the GPU (and optionally the CPU workers):
 *  A  coloured textures + a tilted LabPBR normal map: PT vs BDPT / VCM / MLT per channel (spectral BSDF, shading normals);
 *  B  a lamp under water, its face marked with the water outside (EmitterMedia): PT vs BDPT / VCM;
 *  C  the same lamp unmarked (vanilla alpha 255, older snapshots): the native probe finds the water.
 * Run from a scratch directory: java -cp <jar> Review3Test.java ['-Dms=8000'] ['-Dcpu=true'] ['-DfilmShift=.3,-.2']
 */
public final class Review3Test {
    static final int W = 160, H = 108;
    static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static float u = .5f;
    static int rgba = -1, rgba0 = -1;
    static int corner = 0;   // per-vertex UVs inside the texel (a tangent frame for the normal map)
    static void vertex(ByteBuffer q, float x, float y, float z, int c) {
        int k = corner++ & 3;
        q.putFloat(x).putFloat(y).putFloat(z).putFloat(u + (k == 2 || k == 3 ? .1f : -.1f)).putFloat(k == 1 || k == 2 ? .8f : .2f).putInt(c);
    }
    static void sheet(ByteBuffer q, float x0, float x1, float y0, float y1, float z0, float z1, int m, boolean up) {
        if (up) { vertex(q, x0, y0, z0, rgba0); vertex(q, x0, y1, z1, rgba); vertex(q, x1, y1, z1, rgba); vertex(q, x1, y0, z0, rgba); }
        else { vertex(q, x0, y0, z0, rgba0); vertex(q, x1, y1, z0, rgba); vertex(q, x1, y1, z1, rgba); vertex(q, x0, y0, z1, rgba); }
        q.putInt(m);
    }
    static void wall(ByteBuffer q, float x, float y0, float y1, float z0, float z1, int m) {   // facing +x
        vertex(q, x, y0, z0, rgba0); vertex(q, x, y1, z0, rgba); vertex(q, x, y1, z1, rgba); vertex(q, x, y0, z1, rgba); q.putInt(m);
    }
    static float[] settings(int integrator, boolean volumes) {
        return new float[]{0, 3, 1, 1, 0, 8, 0, 0, volumes ? 1 : 0, 1, 0, 0, 1, 0, .012f, .5f, 0, 7, integrator, .05f, .75f, .3f, 0, 0, 0};
    }
    static double[] roi(float[] img) {
        double[] s = new double[3];
        for (int y = H / 5; y < H - H / 5; y++) for (int x = W / 5; x < W - W / 5; x++) {
            int i = 4 * (y * W + x); float n = Math.max(1e-9f, img[i + 3]);
            for (int c = 0; c < 3; ++c) s[c] += img[i + c] / n;
        }
        return s;
    }
    static float[] run(int integrator, boolean volumes, float[] cam, int ms, boolean cpu) throws Exception {
        NativeBridge.offlineBegin(W, H, settings(integrator, volumes), cam, null, true);
        ByteBuffer s = buffer(W * H * 16);
        long t0 = System.nanoTime();
        if (cpu) { NativeBridge.offlineCpuStart(10); Thread.sleep(ms); NativeBridge.offlineCpuStop(); NativeBridge.offlineCpuRead(s, null, null, null); }
        else if (integrator <= 1) { while ((System.nanoTime() - t0) / 1e6 < ms) NativeBridge.offlineRender(16, 0, 0, W, H); NativeBridge.offlineRead(s, null, null, null, null); }
        else { while ((System.nanoTime() - t0) / 1e6 < ms) NativeBridge.offlineRender(1, 0, 0, W, H); NativeBridge.offlineRead(s, null, null, null, null); }
        float[] img = new float[W * H * 4]; s.asFloatBuffer().get(img);
        return img;
    }
    static void compare(String label, boolean volumes, float[] cam, int ms, boolean cpu) throws Exception {
        double[] ref = roi(run(0, volumes, cam, 2 * ms, false));
        System.out.printf("%s  PT (GPU, %d ms) ROI rgb %.3f %.3f %.3f%n", label, 2 * ms, ref[0], ref[1], ref[2]);
        String[] names = {"PT", "", "BDPT", "VCM", "PPM", "SPPM", "MLT"};
        for (String k : System.getProperty("list", "2,3,6").split(",")) {
            int id = Integer.parseInt(k.trim());
            double[] r = roi(run(id, volumes, cam, ms, cpu));
            System.out.printf("%s  %-4s %s ratio to PT  R %.4f  G %.4f  B %.4f%n", label, names[id], cpu ? "CPU" : "GPU", r[0] / ref[0], r[1] / ref[1], r[2] / ref[2]);
        }
    }
    public static void main(String[] a) throws Exception {
        int ms = Integer.getInteger("ms", 8000);
        boolean cpu = Boolean.getBoolean("cpu");
        NativeBridge.load();
        try {
            // -DfilmShift=sx,sy: every technique on a film shifted by a sub-pixel jitter (Ray Reconstruction cinema frames)
            String shift = System.getProperty("filmShift");
            if (shift != null) {
                String[] s = shift.split(",");
                NativeBridge.offlineFilm(Float.parseFloat(s[0]), Float.parseFloat(s[1]), true);
                System.out.println("film shifted by " + shift + " px (specular guides on)");
            }
            // atlas: 4 texels: red, green, light grey, glass
            ByteBuffer atlas = buffer(16);
            atlas.putInt(0xff2020d8).putInt(0xff30c830).putInt(0xffbbbbbb).putInt(0x60ffffff).flip();
            // ---- A: coloured room, tilted normal map on every texel (LabPBR: R,G normal xy, B AO; spec: smoothness, f0)
            if (!Boolean.getBoolean("skipA")) {
                ByteBuffer spec = buffer(16), normal = buffer(16);
                for (int i = 0; i < 4; ++i) { spec.putInt(0x00000a90); normal.putInt(0xffffa8a0); }
                spec.flip(); normal.flip();
                ByteBuffer q = buffer(1000);
                u = .125f; sheet(q, -6, 6, 0, 0, -6, 6, 0, true);                      // red floor (normal mapped)
                u = .375f; wall(q, -2.5f, 0, 5, -6, 6, 0);                          // green wall facing +x
                u = .625f; sheet(q, -1.5f, 1.5f, 3, 3, -1.5f, 1.5f, 5 | (24 << 8), false);   // lamp
                u = .625f; sheet(q, -.5f, .5f, 1.2f, 1.2f, -.5f, .5f, 0, true);         // occluder
                int quads = q.position() / 100; q.flip();
                NativeBridge.offlineReset();
                NativeBridge.offlineAtlas(4, 1, atlas); atlas.rewind();
                NativeBridge.offlinePbr(4, 1, spec, normal);
                NativeBridge.offlineSection(0, 0, 0, q, quads);
                float[] c = new float[32]; c[0] = .6f; c[1] = 2.6f; c[4] = -1; c[6] = 1; c[11] = -1; c[12] = .9f; c[13] = (float)W / H; c[15] = 1; c[17] = 0; c[18] = -1; c[23] = 100;
                compare("A coloured+normal map", false, c, ms, cpu);
            }
            // ---- B / C: lamp under water (bottom face, emitting downward), camera above the water
            for (int marked = 1; marked >= 0; --marked) {
                ByteBuffer q = buffer(1000);
                rgba0 = -1; rgba = -1;
                u = .625f; sheet(q, -40, 40, 0, 0, -40, 40, 0, true);                     // floor
                sheet(q, -40, 40, 4, 4, -40, 40, 3, true);                                // water surface
                if (marked == 1) { rgba0 = 0x03ffffff; rgba = 0x00ffffff; }              // EmitterMedia: water (plain tint)
                sheet(q, -1.5f, 1.5f, 2, 2, -1.5f, 1.5f, 5 | (40 << 8), false);
                rgba0 = -1; rgba = -1;
                int quads = q.position() / 100; q.flip();
                NativeBridge.offlineReset();
                NativeBridge.offlineAtlas(4, 1, atlas); atlas.rewind();
                NativeBridge.offlineSection(0, 0, 0, q, quads);
                float[] c = new float[32]; c[0] = 2.6f; c[1] = 7f; c[4] = -1; c[6] = 1; c[11] = -1; c[12] = .7f; c[13] = (float)W / H; c[15] = 1; c[17] = 0; c[18] = -1; c[23] = 100;
                compare(marked == 1 ? "B lamp under water (marked)" : "C lamp under water (probed)", true, c, ms, cpu);
            }
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}

