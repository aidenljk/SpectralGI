package dev.spectralgi;

import java.util.Locale;

/** The zenith sun fills this narrow crop, both directly and in a
 * flat pool. Compare the two films before exposure and denoising.
 * A neighbouring pixel cannot make up for a missing glint. */
public final class CameraGlintTest {
    private static final int SIDE=32;
    private static final double R0=Math.pow((1.3335-1)/(1.3335+1),2);

    private static double[] frame(SceneSnapshot pool,OfflineSettings settings,boolean reflection) {
        var camera=pool.camera.clone();
        camera[4]=camera[11]=reflection?-1:1;
        NativeBridge.offlineBegin(SIDE,SIDE,settings.toNative(0),camera,null,true);
        for(int i=0;i<6;i++) NativeBridge.offlineRender(1,0,0,SIDE,SIDE);
        var film=RecordingReplayTest.bytes(SIDE*SIDE*16);
        NativeBridge.offlineRead(film,null,null,null,null);
        var y=new double[SIDE*SIDE];
        for(int i=0;i<y.length;i++) {
            int p=16*i;
            if(film.getFloat(p+12)!=6) throw new AssertionError("wrong sample count");
            y[i]=(.2126*film.getFloat(p)+.7152*film.getFloat(p+4)+.0722*film.getFloat(p+8))/6;
            if(!(y[i]>0) || !Double.isFinite(y[i])) throw new AssertionError("invalid film at "+i);
        }
        return y;
    }

    private static void compare(SceneSnapshot pool,int mode,boolean dispersion) {
        var options=OfflineSettings.photo();
        options.volumes=false;
        options.adaptive=true;
        options.adaptiveForce=mode;
        options.waterDispersion=dispersion;
        options.seed=12395;
        var direct=frame(pool,options,false);
        var reflected=frame(pool,options,true);
        String summary=NativeBridge.offlineAdaptive();
        double sum=0,lo=Double.POSITIVE_INFINITY,hi=0;
        for(int i=0;i<direct.length;i++) {
            double ratio=reflected[i]/direct[i];
            sum+=ratio;
            lo=Math.min(lo,ratio);
            hi=Math.max(hi,ratio);
        }
        double mean=sum/direct.length;
        System.out.printf(Locale.ROOT,"mode %d dispersion %b min/mean/max %.8f %.8f %.8f, Fresnel %.8f%n",
                mode,dispersion,lo,mean,hi,R0);
        if(lo<.85*R0 || hi>1.15*R0 || Math.abs(mean/R0-1)>(dispersion?.045:.008))
            throw new AssertionError("wrong glint energy or missing pixel");
        if(dispersion && !summary.contains("wavelength reconnection in ")) throw new AssertionError(summary);
    }

    public static void main(String[] args) {
        var pool=RecordingReplayTest.lake();
        pool.sections.clear();
        var b=RecordingReplayTest.bytes(200);
        RecordingReplayTest.plane(b,1,true,0,0xff050505);
        RecordingReplayTest.plane(b,4,true,3,-1);
        pool.sections.add(new SceneSnapshot.Section(0,0,0,2,b.flip()));
        pool.camera[12]=.001f;
        pool.camera[17]=1;
        NativeBridge.loadOffline();
        try {
            pool.uploadOffline();
            for(int mode:new int[]{2,5}) {
                compare(pool,mode,false);
                compare(pool,mode,true);
            }
        } finally {
            NativeBridge.offlineClose();
        }
        System.out.println("PASS direct and reflected solar radiance, raw Adaptive PT and wavelength reconnection");
    }
}
