package dev.spectralgi;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/** Lifecycle on the actual adaptive device programs. No external scene. */
public final class AdaptiveLifecycleTest {
    private static void check(boolean ok,String message) {
        if(!ok) throw new AssertionError(message);
    }

    private record Film(int side,ByteBuffer sum,ByteBuffer square) {
        static Film read(int side,int n) {
            var sum=RecordingReplayTest.bytes(side*side*16);
            var square=RecordingReplayTest.bytes(side*side*16);
            NativeBridge.offlineRead(sum,square,null,null,null);
            check(NativeBridge.offlinePasses()==n,"wrong image count "+NativeBridge.offlinePasses());
            boolean signal=false;
            for(int i=0;i<side*side*16;i+=16) {
                check(sum.getFloat(i+12)==n && square.getFloat(i+12)==n,"count at "+i);
                for(int c=0;c<12;c+=4) {
                    double x=sum.getFloat(i+c),q=square.getFloat(i+c);
                    check(Double.isFinite(x) && Double.isFinite(q) && q>=0,"invalid moment");
                    if(n==0) check(x==0 && q==0,"pilot leaked into image");
                    if(n==1) check(Math.abs(x*x-q)<1.e-6*(1+q),"second moment before fold");
                    if(n>1) check(q*n+1.e-5*(1+n*q)>=x*x,"negative second central moment");
                    signal|=x!=0;
                }
            }
            if(n>0) check(signal,"black film");
            return new Film(side,sum,square);
        }
    }

    private static void begin(SceneSnapshot scene,OfflineSettings settings,int side,int warm) {
        NativeBridge.offlineWarmAdaptive(warm);
        NativeBridge.offlineBegin(side,side,settings.toNative(scene.cameraMedium),scene.camera,null,true);
    }

    private static void steps(int side,int count) {
        for(int i=0;i<count;++i) NativeBridge.offlineRender(1,0,0,side,side);
    }

    private static Film fresh(int side) {
        steps(side,1);
        Film.read(side,0);
        steps(side,19);
        Film.read(side,0);
        check(NativeBridge.offlineAdaptive().contains("decision 1:"),"pilot never decided");
        steps(side,1);
        return Film.read(side,1);
    }

    private static void canopy() {
        var world=RecordingReplayTest.lake();
        world.sections.clear();
        world.camera[4]=1;
        world.camera[11]=1;
        world.camera[17]=1;
        var options=OfflineSettings.photo();
        options.adaptive=true;
        options.samples=32;
        var basic=options.toNative(world.cameraMedium);
        for(int material : new int[]{4,4|256}) {
            // Half the frame sees the lower face of a card. Labels, not shape or tint,
            // distinguish a marked leaf from a generic cutout.
            var sheet=RecordingReplayTest.bytes(100);
            RecordingReplayTest.plane(sheet,14,false,material,-1);
            for(int i=0;i<4;++i) sheet.putFloat(i*24,.5f*sheet.getFloat(i*24));
            world.sections.clear();
            world.sections.add(new SceneSnapshot.Section(0,0,0,1,sheet.flip()));
            world.uploadOffline();
            NativeBridge.offlineWarmAdaptive(0);
            NativeBridge.offlineBegin(17,17,options.withBudget(basic),world.camera,null,true);
            check(NativeBridge.offlineCameraAdaptive()==(material!=4),"canopy material "+material);
            var lengths=RecordingReplayTest.bytes(96*54*4);
            NativeBridge.offlineWaterPath(96,54,lengths);
            for(int i=0;i<lengths.capacity();i+=4) check(lengths.getFloat(i)==0,"class leaked into water path");
            if(material!=4) {
                steps(17,1);
                Film.read(17,1);
                check(NativeBridge.offlineAdaptive().contains("daylit canopy"),"canopy summary");
                world.camera[17]=0;
                NativeBridge.offlineBegin(17,17,options.withBudget(basic),world.camera,null,true);
                check(!NativeBridge.offlineCameraAdaptive(),"night canopy");
                world.camera[17]=1;
                options.adaptiveCanopy=false;
                var legacy=options.withBudget(basic);
                check(legacy.length==39 && legacy[38]==1,"water-only API");
                NativeBridge.offlineBegin(17,17,legacy,world.camera,null,true);
                check(!NativeBridge.offlineCameraAdaptive(),"canopy override");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var lake=RecordingReplayTest.lake();
        lake.sections.clear();
        var b=RecordingReplayTest.bytes(200);
        RecordingReplayTest.plane(b,1,true,0,-1);
        RecordingReplayTest.plane(b,4,true,3,-1);
        lake.sections.add(new SceneSnapshot.Section(0,0,0,2,b.flip()));
        lake.camera[17]=1;
        var options=OfflineSettings.photo();
        options.adaptive=true;
        options.waterDispersion=false;
        NativeBridge.loadOffline();
        try {
            lake.uploadOffline();
            if (System.getenv("SPECTRALGI_ADAPT_TRIALS")==null && System.getenv("SPECTRALGI_RECON_PILOT")==null) {
                options.samples=32;
                var unbudgeted=options.toNative(lake.cameraMedium);
                var water=options.withBudget(unbudgeted);
                check(water.length==40 && water[39]==1 && water[38]==1 && water[37]==32,"automatic water guide");
                NativeBridge.offlineWarmAdaptive(0);
                NativeBridge.offlineBegin(17,17,water,lake.camera,null,true);
                check(NativeBridge.offlineCameraAdaptive(),"water selection");
                steps(17,1);
                Film kept=Film.read(17,1);
                String waterLog=NativeBridge.offlineAdaptive();
                check(waterLog.contains("camera paths (water guide"),"water report");
                check(waterLog.contains(", 0 light guide bytes"),waterLog);
                if(System.getenv("SPECTRALGI_ADAPT_KFORCE")==null && System.getenv("SPECTRALGI_HERO_CONTROL")==null)
                    check(waterLog.contains(", 0 path scratch bytes"),waterLog);
                if(System.getenv("SPECTRALGI_ADAPT_IMAGES")==null)
                    check(waterLog.contains(", 0 iteration image bytes"),waterLog);
                options.adaptiveWater=false;
                var leaves=options.withBudget(unbudgeted);
                check(leaves.length==40 && leaves[38]==0 && leaves[39]==1,"independent canopy switch");
                options.adaptiveCanopy=false;
                var timed=options.withBudget(unbudgeted);
                check(timed.length==38 && timed[36]==0 && timed[37]==32 && unbudgeted.length<38,"budget fields");
                NativeBridge.offlineWarmAdaptive(0);
                // Retain the existing moments and change estimator both ways.
                NativeBridge.offlineBegin(17,17,timed,lake.camera,null,false);
                steps(17,1);
                Film pilot=Film.read(17,1);
                check(pilot.sum.equals(kept.sum) && pilot.square.equals(kept.square),"retained film changed during pilot");
                NativeBridge.offlineBegin(17,17,water,lake.camera,null,false);
                steps(17,1);
                Film.read(17,2);
                check(NativeBridge.offlineAdaptive().contains("camera paths (water guide"),"camera plan restored");
                NativeBridge.offlineBegin(17,17,timed,lake.camera,null,true);
                check(!NativeBridge.offlineCameraAdaptive(),"water override");
                steps(17,12);
                Film.read(17,0);
                steps(17,1);
                Film.read(17,1);
                check(NativeBridge.offlineAdaptive().contains("12 initial trials"),"short calibration");
                // A subsequent unbudgeted API call must restore the original schedule.
                options.samples=1024;
                options.adaptiveWater=true;
            }
            begin(lake,options,17,0);
            fresh(17);
            begin(lake,options,17,1);
            steps(17,3);
            Film saved=Film.read(17,3);
            int prior=NativeBridge.offlineIteration();
            check(prior==3,"warm frame remeasured");
            begin(lake,options,17,1);
            NativeBridge.offlineResume(saved.sum,saved.square,null,null,3,prior);
            steps(17,1);
            Film resumed=Film.read(17,3);
            check(resumed.sum.equals(saved.sum) && resumed.square.equals(saved.square),"resume changed film during pilot");
            steps(17,20);
            Film.read(17,4);
            // Both dimensions produce four 16x16 tiles. Pixel capacity differs.
            begin(lake,options,32,1);
            fresh(32);
            options.adaptiveMerging=false;
            begin(lake,options,32,1);
            fresh(32);
            begin(lake,options,32,2);
            fresh(32);
            options.adaptiveForce=5;
            options.waterDispersion=true;
            begin(lake,options,31,1);
            steps(31,1);
            Film.read(31,1);
            steps(31,3);
            Film.read(31,4);
            String summary=NativeBridge.offlineAdaptive();
            String forced=System.getenv("SPECTRALGI_ADAPT_KFORCE");
            if("3".equals(forced)) {
                check(summary.contains("mean 3.00 samples/iteration"),summary);
                var match=java.util.regex.Pattern.compile(", ([0-9]+) path scratch bytes").matcher(summary);
                check(match.find() && Long.parseLong(match.group(1))>=31L*31*4*16,summary);
                String log=System.getenv("SPECTRALGI_ADAPTIVE_TILES");
                if(log!=null) check(Files.readString(Path.of(log)).trim().replaceAll("\\s+"," ")
                        .equals("tiles 2 2 3 3 3 3"),"forced sample map");
            }
            System.out.println(summary);
            if (System.getenv("SPECTRALGI_ADAPT_TRIALS")==null && System.getenv("SPECTRALGI_RECON_PILOT")==null)
                canopy();
        } finally {
            try { NativeBridge.offlineWarmAdaptive(0); }
            finally { NativeBridge.offlineClose(); }
        }
        System.out.println("PASS adaptive pilots, warm start, resume, same-grid resize, mode switch and odd reconnection");
    }
}
