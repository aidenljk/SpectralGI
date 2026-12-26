package dev.spectralgi;

import java.util.Locale;

/** Cold-load all Adaptive families in one request, then reuse them. */
public final class AdaptiveStartupTest {
    private static final int WIDTH=128, HEIGHT=72;

    private static double begin(SceneSnapshot scene,OfflineSettings settings) {
        long start=System.nanoTime();
        NativeBridge.offlineBegin(WIDTH,HEIGHT,settings.toNative(scene.cameraMedium),scene.camera,null,true);
        long linked=System.nanoTime();
        var film=RecordingReplayTest.bytes(WIDTH*HEIGHT*16);
        for(int i=0;i<23;i++) NativeBridge.offlineRender(1,0,0,WIDTH,HEIGHT);
        NativeBridge.offlineRead(film,null,null,null,null);
        int n=NativeBridge.offlinePasses();
        if(n<1) throw new AssertionError("missing image iterations");
        double sum=0;
        for(int i=0;i<WIDTH*HEIGHT;i++) {
            for(int k=0;k<3;k++) sum+=film.getFloat(16*i+4*k);
            if(film.getFloat(16*i+12)!=n) throw new AssertionError("missing sample "+i);
        }
        if(!(sum>0) || !Double.isFinite(sum)) throw new AssertionError("invalid film");
        System.out.printf(Locale.ROOT,"begin %.3f s, render %.3f s, %d image iterations, RGB sum %.7f%n",
                (linked-start)*1.e-9,(System.nanoTime()-linked)*1.e-9,n,sum);
        return sum/n;
    }

    public static void main(String[] args) {
        var scene=RecordingReplayTest.lake();
        scene.camera[13]=(float)WIDTH/HEIGHT;
        var settings=OfflineSettings.photo();
        settings.adaptive=true;
        settings.waterDispersion=!Boolean.getBoolean("noReconnection");
        settings.seed=81754;
        NativeBridge.loadOffline();
        try {
            scene.uploadOffline();
            // Force the same estimator mix on both runs. Pilot timings are
            // free to vary with unrelated CPU and GPU scheduling decisions.
            settings.adaptiveForce=2;
            double first=begin(scene,settings),again=begin(scene,settings);
            if(Math.abs(again/first-1)>.002) throw new AssertionError("energy changed on reuse");
        } finally {
            NativeBridge.offlineClose();
        }
        System.out.println("PASS Adaptive program load, first frame and reuse");
    }
}
