import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** JNI contract, same-size scene transitions and concurrent OptiX lifetimes, without any game classes. */
public final class NativeBoundaryTest {
    static final int W = 48, H = 32, BYTES = W * H * 16;
    static final float[] SETTINGS = {0,3,1,1,0,0,0,0,0,1,0,0,1,0,.01f,.5f,0,17};

    static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    static void reject(Runnable call, String phrase) {
        try { call.run(); }
        catch (IllegalStateException error) {
            if (!error.getMessage().contains(phrase)) throw error;
            return;
        }
        throw new AssertionError("Missing rejection for " + phrase);
    }

    static float[] camera() {
        float[] c = new float[32];
        c[1] = 2; c[4] = -1; c[6] = 1; c[11] = -1; c[12] = .7f; c[13] = (float) W / H;
        c[15] = 1; c[17] = 1; c[18] = -1; c[23] = 100;
        return c;
    }

    static ByteBuffer floor() {
        ByteBuffer q = buffer(100);
        for (int i = 0; i < 4; i++) {
            int x = i < 2 ? -1 : 1, z = i == 0 || i == 3 ? -1 : 1;
            q.putFloat(8*x).putFloat(0).putFloat(8*z).putFloat(.5f+.45f*x).putFloat(.5f+.45f*z).putInt(-1);
        }
        return q.putInt(0).flip();
    }

    static ByteBuffer image(boolean metal) {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,buffer(4).putInt(0,0xffa0a0a0));
        if (metal) NativeBridge.offlinePbr(1,1,buffer(4).putInt(0,0xff00fff8),buffer(4).putInt(0,0xffff8080));
        NativeBridge.offlineSection(0,0,0,floor(),1);
        NativeBridge.offlineBegin(W,H,SETTINGS,camera(),null,true);
        NativeBridge.offlineRender(4,0,0,W,H);
        ByteBuffer out = buffer(BYTES);
        NativeBridge.offlineRead(out,null,null,null,null);
        if (out.getFloat(12) != 4) throw new AssertionError("Wrong film sample count");
        return out;
    }

    static void transitions() {
        var original = image(false);
        var coated = image(true);
        var restored = image(false);
        if (original.equals(coated)) throw new AssertionError("Specular atlas had no effect");
        if (!original.equals(restored)) throw new AssertionError("PBR data leaked into the next snapshot");
        System.out.println("PASS same-size atlas reset");
    }

    static void buffers() {
        ByteBuffer tiny = buffer(BYTES - 1);
        float[] bad = java.util.Arrays.copyOf(camera(), 128);
        bad[63] = 1; bad[64] = Float.MAX_VALUE;
        reject(() -> NativeBridge.offlineBegin(W,H,SETTINGS,bad,null,true),"water impact");
        bad[64] = 0; bad[67] = Float.MAX_VALUE;
        reject(() -> NativeBridge.offlineBegin(W,H,SETTINGS,bad,null,true),"water impact");
        bad[63] = bad[67] = 0;
        bad[55] = 1.2f;
        reject(() -> NativeBridge.offlineBegin(W,H,SETTINGS,bad,null,true),"ground reflectance");
        bad[55] = 0; bad[127] = -1;
        reject(() -> NativeBridge.offlineBegin(W,H,SETTINGS,bad,null,true),"horizon sector");
        bad[127] = 0; bad[52] = 100_000;
        reject(() -> NativeBridge.offlineBegin(W,H,SETTINGS,bad,null,true),"horizon distance");
        reject(() -> NativeBridge.offlineRead(tiny,null,null,null,null),"too small");
        float[] budget=java.util.Arrays.copyOf(SETTINGS,38);
        budget[36]=-1;
        reject(() -> NativeBridge.offlineBegin(W,H,budget,camera(),null,true),"invalid offline budget");
        budget[36]=1;
        budget[37]=Float.POSITIVE_INFINITY;
        reject(() -> NativeBridge.offlineBegin(W,H,budget,camera(),null,true),"non-finite offline setting");
        reject(() -> NativeBridge.offlineRead(null,null,null,null,ByteBuffer.allocate(BYTES)),"too small");
        reject(() -> NativeBridge.offlineResume(tiny,null,null,null,0,0),"too small");
        reject(() -> NativeBridge.offlineResumeFilm(null,null,null,null,tiny,0,0),"too small");
        reject(() -> NativeBridge.offlineReadSpecular(tiny),"too small");
        reject(() -> NativeBridge.offlineAtlas(-1,0,tiny),"atlas dimensions");
        reject(() -> NativeBridge.offlineRender(1,1,0,W,H),"tile outside film");
        reject(() -> NativeBridge.offlineRender(1,Integer.MAX_VALUE,0,2,H),"tile outside film");
        reject(() -> NativeBridge.denoiseOidn(W,H,buffer(1),null,null,buffer(BYTES)),"too small");
        reject(() -> NativeBridge.denoiseSpectralOidn(W,H,buffer(BYTES),null,null,buffer(1),false),"too small");
        reject(() -> NativeBridge.denoiseUpscale(W,H,tiny,tiny,tiny,null,tiny,true),"too small");
        reject(() -> NativeBridge.denoiseTemporal(W,H,tiny,tiny,tiny,tiny,null,tiny,true),"too small");
        NativeBridge.offlineCpuStart(2);
        try { reject(() -> NativeBridge.offlineCpuRead(tiny,null,null,null),"too small"); }
        finally { NativeBridge.offlineCpuStop(); }
        NativeBridge.offlineRead(buffer(BYTES),null,null,null,null);
        System.out.println("PASS JNI bounds and recovery");
    }

    static void live() {
        for (int i=0; i<3; i++) {
            NativeBridge.load();
            try {
                NativeBridge.atlas(1,1,buffer(4).putInt(0,-1));
                NativeBridge.section(0,0,0,floor(),1);
                for (int k=0; k<50; k++) NativeBridge.render(0,W,H,camera(),33,3,0);
                NativeBridge.readLinear(buffer(BYTES));
            } finally { NativeBridge.close(); }
        }
    }

    public static void main(String[] args) throws Exception {
        NativeBridge.loadOffline();
        try {
            transitions();
            buffers();
            var render = CompletableFuture.runAsync(NativeBoundaryTest::live);
            try {
                for (int i=0; i<3; i++) {
                    NativeBridge.offlineClose();
                    image(false);
                }
            } finally { render.get(180,TimeUnit.SECONDS); }
            System.out.println("PASS concurrent live and offline restarts");
        } finally { NativeBridge.offlineClose(); }
    }
}
