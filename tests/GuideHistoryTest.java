package dev.spectralgi;

import dev.spectralgi.api.Lens;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** A finite square leaves a mix of sky, subpixel edges and unambiguous
 * hits. Exercise the real camera kernels, including the guide-only bank. */
public final class GuideHistoryTest {
    private static final int N = 67;
    private static final String[] NAMES = {"sum", "squares", "albedo", "normal", "motion"};
    private final SceneSnapshot scene = RecordingReplayTest.lake();
    private final OfflineSettings options = OfflineSettings.photo();
    private final float[] previous;

    private GuideHistoryTest() {
        scene.sections.clear();
        var q = RecordingReplayTest.bytes(100);
        RecordingReplayTest.plane(q, 2, true, 0, -1);
        scene.sections.add(new SceneSnapshot.Section(0, 0, 0, 1, q.flip()));
        scene.camera[12] = 1.12f;
        previous = scene.camera.clone();
        previous[0] -= .61f;
        previous[2] += .23f;
        options.adaptive = false;
        options.seed = 731;
        options.lens = new Lens(7, 2, 60, 7, 13, 1);
        scene.uploadOffline();
        NativeBridge.offlineFilm(-.23f, .17f, false);
    }

    private void begin() {
        NativeBridge.offlineBegin(N, N, options.toNative(0, 8), scene.camera, previous, true);
    }

    private static ByteBuffer[] read() {
        ByteBuffer[] b = new ByteBuffer[5];
        Arrays.setAll(b, k -> RenderQueue.direct(N, N));
        NativeBridge.offlineRead(b[0], b[1], b[2], b[3], b[4]);
        return b;
    }

    private static void equal(ByteBuffer[] a, ByteBuffer[] b, int start) {
        for (int i = start; i < 5; ++i) {
            int pos = a[i].mismatch(b[i]);
            if (pos >= 0) throw new AssertionError(NAMES[i] + " differs at pixel " + pos / 16);
        }
    }

    private void restore(ByteBuffer[] b) {
        int pass = NativeBridge.offlinePasses(), it = NativeBridge.offlineIteration();
        begin();
        NativeBridge.offlineResumeFilm(b[0], b[1], b[2], b[3], b[4], pass, it);
        equal(b, read(), 0);
    }

    private static void trace(int samples) {
        NativeBridge.offlineRender(samples, 0, 0, N, N);
    }

    private static void ownership(ByteBuffer start, ByteBuffer end) {
        int prior = 0, late = 0, sky = 0;
        for (int p = 0; p < N*N*16; p += 16) {
            float a = start.getFloat(p+8), b = end.getFloat(p+8);
            if (a == 0 && b > 0) {
                if (Math.abs(b-10) > .001f) throw new AssertionError("invalid late hit");
                late++;
            } else {
                if (a == 0) sky++;
                else prior++;
                for (int c = 0; c < 16; c += 4)
                    if (start.getInt(p+c) != end.getInt(p+c)) throw new AssertionError("lost first sample");
            }
        }
        if (prior == 0 || late == 0 || sky == 0) throw new AssertionError("incomplete coverage");
        System.out.printf("first %d, later %d, sky %d%n", prior, late, sky);
    }

    private void camera() {
        begin();
        trace(32);
        var ref = read();
        begin();
        trace(1);
        var early = read();
        ownership(early[4], ref[4]);
        restore(early);
        trace(3);
        restore(read());
        for (int n : new int[]{1, 7, 20}) trace(n);
        equal(ref, read(), 0);

        // A CPU-only photo already has 32 GPU guides but zero GPU passes.
        begin();
        NativeBridge.offlineAov();
        var guides = read();
        equal(ref, guides, 2);
        restore(guides);
        trace(1);
        equal(guides, read(), 4);
    }

    private void run() {
        camera();
        options.integrator = OfflineSettings.Integrator.BRANCHED;
        options.bsdfSplits = 2;
        options.splitDepth = 1;
        camera();
        for (var mode : new OfflineSettings.Integrator[]{OfflineSettings.Integrator.BDPT,
                OfflineSettings.Integrator.VCM, OfflineSettings.Integrator.PPM, OfflineSettings.Integrator.PATH}) {
            options.integrator = mode;
            options.adaptive = mode == OfflineSettings.Integrator.PATH;
            begin();
            trace(1);
            var saved = read();
            if (saved[2].getFloat(12) != 32) throw new AssertionError("missing guides");
            restore(saved);
            trace(1);
            equal(saved, read(), 2);
            System.out.println(options.adaptive ? "Adaptive" : mode);
        }
    }

    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            new GuideHistoryTest().run();
            System.out.println("PASS guide history");
        } finally { NativeBridge.offlineClose(); }
    }
}
