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
                String log=System.getenv("SPECTRALGI_ADAPTIVE_TILES");
                if(log!=null) check(Files.readString(Path.of(log)).trim().replaceAll("\\s+"," ")
                        .equals("tiles 2 2 3 3 3 3"),"forced sample map");
            }
            System.out.println(summary);
        } finally {
            try { NativeBridge.offlineWarmAdaptive(0); }
            finally { NativeBridge.offlineClose(); }
        }
        System.out.println("PASS adaptive pilots, warm start, resume, same-grid resize, mode switch and odd reconnection");
    }
}
