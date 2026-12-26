package dev.spectralgi;

import dev.spectralgi.api.Lens;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import java.util.List;
import java.util.Locale;

/** Integrate a finite solar disk in sensor coordinates. A centred emitter
 * projects to a circle. A pupil sample just translates this circle in the
 * absence of an occluder. All tested supports fit on the sensor. */
public final class DirectDiskTest {
    static final int SIDE=32;
    static final float TANGENT=.036f;
    static final int CLEAR=0, HALF=1, FILM=2, FOG=3, WATER=4;
    static final double COS=1-1.105e-5;

    static SceneSnapshot scene(int cover) {
        var s=RecordingReplayTest.lake();
        s.sections.clear();
        boolean reflected=cover>=WATER;
        if(reflected) cover-=WATER;
        var b=RecordingReplayTest.bytes(300);
        if(reflected) {
            // A plane above the camera covers only the reflected ray.
            // The incident leg sees water first. Keep a black floor.
            RecordingReplayTest.plane(b,8,true,3,-1);
            if(cover!=CLEAR && cover!=FOG) RecordingReplayTest.plane(b,4,true,0,0xff000000);
        }
        if(cover==CLEAR || cover==FOG) {
            RecordingReplayTest.plane(b,4,true,0,0xff000000);
        } else {
            float end=cover==HALF?8:16;
            for(int i=3;i>=0;i--)
                b.putFloat(i<2?0:end).putFloat(14).putFloat(i==0||i==3?0:16)
                        .putFloat(.5f).putFloat(.5f).putInt(cover==HALF?0xff000000:-1);
            b.putInt(cover==HALF?0:7);
        }
        s.sections.add(new SceneSnapshot.Section(0,0,0,b.position()/100,b.flip()));
        if(!reflected) s.camera[4]=s.camera[11]=1;
        s.camera[17]=1;
        if(cover==FOG) s.camera=Environment.from(s.camera)
                .fogVolumes(List.of(new FogVolume(8,16,8,3,1,3,.14f))).snapshot();
        return s;
    }

    static double total(OfflineSettings options,int cover,float tangent,float dx,float dy,int spp) {
        var s=scene(cover);
        s.camera[12]=tangent;
        s.uploadOffline();
        NativeBridge.offlineFilm(dx,dy,false);
        NativeBridge.offlineBegin(SIDE,SIDE,options.toNative(0),s.camera,null,true);
        for(int i=0;i<spp;i+=8) NativeBridge.offlineRender(8,0,0,SIDE,SIDE);
        var film=RecordingReplayTest.bytes(SIDE*SIDE*16);
        var square=tangent>.1f?RecordingReplayTest.bytes(film.capacity()):null;
        NativeBridge.offlineRead(film,square,null,null,null);
        double sum=0,variance=0,signal=0;
        for(int p=0;p<film.capacity();p+=16) {
            if(film.getFloat(p+12)!=spp) throw new AssertionError("unexpected sample count");
            // For the unresolved sun only a few pixels are involved.
            // Keep the bright source while excluding most skylight.
            int x=p/16%SIDE,y=p/16/SIDE;
            if(tangent>.1f && (Math.abs(x+.5-SIDE*.5)>2 || Math.abs(y+.5-SIDE*.5)>2)) continue;
            if(square!=null) {
                double green=film.getFloat(p+4)/spp;
                signal+=green;
                variance+=square.getFloat(p+4)/spp-green*green;
            }
            sum+=.2126*film.getFloat(p)+.7152*film.getFloat(p+4)+.0722*film.getFloat(p+8);
        }
        if(square!=null) {
            // Per-sample second moment, summed over detector pixels before averaging.
            double relative=variance/(signal*signal);
            System.out.printf(Locale.ROOT,"unresolved disk relative variance %.7g%n",relative);
            if(!(relative>=0 && relative<.15)) throw new AssertionError("unstable disk");
        }
        return sum/spp;
    }
    static void expect(String label,double ratio,double target,double tolerance) {
        System.out.printf(Locale.ROOT,"%s measured %.7f target %.7f%n",label,ratio,target);
        if(!(Math.abs(ratio-target)<tolerance)) throw new AssertionError(label);
    }

    static double mirror(OfflineSettings options,double reference) {
        // A flat horizontal mirror preserves the solid angle of a disk
        // centred on the zenith. Across that disk the normal-incidence
        // reflectance is constant to within the precision needed here.
        double expected=Math.pow((1.3335-1)/(1.3335+1),2);
        double open=total(options,WATER+CLEAR,TANGENT,.32f,-.23f,512);
        expect("water image",open/reference,expected,.00065);
        double filtered=total(options,WATER+FILM,TANGENT,.32f,-.23f,512);
        expect("water image through film",filtered/open,1-Math.pow(.45/2.45,2),.034);
        double masked=total(options,WATER+HALF,TANGENT,0,0,512);
        expect("half water image",masked/open,.5,.025);
        options.lens=new Lens(8,16,36,6,17,1.35f);
        options.waterDispersion=true;
        options.filterRadius=1.5f;
        double full=total(options,WATER+CLEAR,.082f,0,0,512);
        double half=total(options,WATER+HALF,.082f,0,0,512);
        expect("dispersive image and pupil",full/open*Math.pow(.082/TANGENT,2),1,.055);
        expect("blocked reflected segment",half/full,.5,.028);
        options.waterDispersion=false;
        options.lens=Lens.PINHOLE;
        options.filterRadius=.5f;
        return open;
    }

    public static void main(String[] args) {
        NativeBridge.loadOffline();
        try {
            var options=OfflineSettings.photo();
            options.adaptive=false;
            options.volumes=false;
            options.filterRadius=.5f;
            options.seed=1497;
            double source=total(options,CLEAR,.001f,0,0,16)/(SIDE*SIDE);
            double focal=.5*SIDE/TANGENT;
            double reference=source*Math.PI*(1/(COS*COS)-1)*focal*focal;
            double reflected=mirror(options,reference);
            expect("shifted box",total(options,CLEAR,TANGENT,.32f,-.23f,256)/reference,1,.016);
            expect("straight film",total(options,FILM,TANGENT,.08f,.25f,512)/reference,
                    1-Math.pow((1.45-1)/(1.45+1),2),.025);
            expect("subpixel",total(options,CLEAR,.22f,.30f,-.09f,1024)/reference,
                    Math.pow(TANGENT/.22,2),.001);
            options.lens=new Lens(8,16,36,6,17,1.35f);
            expect("shifted aperture",total(options,CLEAR,TANGENT,-.2f,.44f,512)/reference,1,.024);
            // The truncated Gaussian need not sum to one on a lattice.
            // Central inversion exchanges the two halves for both filters.
            for(float radius:new float[]{.5f,1.6f}) {
                options.filterRadius=radius;
                double open=total(options,CLEAR,TANGENT,0,0,512);
                double half=total(options,HALF,TANGENT,0,0,512);
                expect("half aperture "+radius,half/open,.5,.02);
            }
            // A vertical direct ray traverses one exponential column
            // and the full diameter of a smooth finite spray volume.
            // The tolerance includes the scattered light in the crop.
            options.filterRadius=.5f;
            options.lens=Lens.PINHOLE;
            options.volumes=true;
            options.fogHeight=12;
            options.fogFalloff=5;
            options.fogDensity=.032f;
            options.fogAnisotropy=0;
            double transmission=Math.exp(-.032*5-16*.14/15);
            expect("height fog and plume",total(options,FOG,TANGENT,0,0,512)/reference,transmission,.014);
            // The water plane is four metres below the eye. The two
            // air legs add eight metres at full density. The ray still
            // traverses the upper column and the plume exactly once.
            expect("reflected column and plume",total(options,WATER+FOG,TANGENT,0,0,1024)/reflected,
                    transmission*Math.exp(-.032*8),.015);
        } finally {
            NativeBridge.offlineFilm(0,0,false);
            NativeBridge.offlineClose();
        }
        System.out.println("PASS direct and reflected solar images, film, aperture, filter shift and occlusion");
    }
}
