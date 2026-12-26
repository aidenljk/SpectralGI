package dev.spectralgi;

import java.util.Random;

/** Independent linear interpolation and display-grade checks. No graphics context. */
public final class LiveDisplayTest {
    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
    static void reject(Runnable action) {
        try { action.run(); throw new AssertionError("Expected invalid display"); }
        catch (IllegalArgumentException expected) { }
    }
    private static double smooth(double x) {
        if (x <= 0) return 0;
        if (x >= 1) return 1;
        return x*x*(3-2*x);
    }

    static void grade(LiveDisplay display) {
        Random rng = new Random(15);
        for (int i=0;i<16384;i++) {
            int rgba = rng.nextInt();
            int result = display.grade(rgba);
            int a = rgba >>> 24;
            check((result >>> 24) == a,"coverage changed");
            check(LiveDisplay.DEFAULT.grade(rgba) == rgba && LiveDisplay.OFF.grade(rgba) == rgba, "default grade");
            double[] x = new double[3];
            for (int j=0;j<3;j++) x[j] = Math.min(1, ((rgba >>> (8*j)) & 255) / Math.max(.003*255,a));
            double y = x[0]*.2126 + x[1]*.7152 + x[2]*.0722;
            double sun = smooth((y-.26)/.36) * smooth((.84-y)/.18);
            for (int j=0;j<3;j++) {
                int c = rgba >>> (8*j) & 255;
                double warm = j==0?.22:j==1?.16:.08;
                double toe = .09*Math.pow(1-x[j],2)/(x[j]+.05);
                double expected = Math.min(255,c+a*display.daylight()*x[j]*(1-x[j])*(toe+sun*warm));
                check(Math.abs((result >>> (8*j) & 255) - expected) < .501, "grade rounding");
            }
        }
    }

    static void capture(LiveDisplay display) {
        var tiers = new SceneSnapshot.LiveTiers(50, 2, 8, 80);
        float[] lens = new float[32];
        int ocean = 0xffaabb03;
        lens[1] = 64;
        var image = new SceneSnapshot.PresentedView(lens, 10000, -8000, 1.75f, ocean, tiers, display);
        lens[1] = 300;
        var scene = image.snapshot(1440,1080);
        check(scene.cameraMedium == ocean && scene.camera[19] == 1 && scene.camera[1] == 64, "resolved crest");
        check(scene.originX == 10000 && scene.originZ == -8000 && scene.exposure == 1.75f, "frame");
        check(scene.camera[13] == 1440f/1080 && scene.liveTiers == tiers, "frustum");
        check(scene.liveDisplay.daylight() == 0 && scene.liveDisplay.fog().equals(LiveDisplay.Fog.CLEAR), "wet fade");
        check(scene.liveDisplay.bloom() == display.bloom() && scene.liveDisplay.night() == display.night(), "wet look");
        scene.camera[1] = -200;
        check(image.lens()[1] == 64 && image.lens()[13] == 0, "modified capture");
        lens[19] = 1;
        var dry = new SceneSnapshot.PresentedView(lens, 0, 0, 0, 0, tiers, display).snapshot(8,8);
        check(dry.camera[19] == 0 && dry.exposure == 1 && dry.liveDisplay == display, "hull exclusion");
        check(display.inMedium(0x1206) == display, "ice");
    }

    public static void main(String[] args) {
        var fog = new LiveDisplay.Fog(-1,32,true,.6f,1,.8f,.9f,.15f);
        var saved = new LiveDisplay(.7f,.6f,.83f,fog);
        check(LiveDisplay.select("on",null,saved) == LiveDisplay.DEFAULT, "old command");
        check(LiveDisplay.select("captured",null,saved) == saved, "captured");
        check(LiveDisplay.select("captured","0",saved).fog().equals(LiveDisplay.Fog.CLEAR), "clear");
        check(LiveDisplay.select("on","captured",saved).fog().equals(fog), "fog alone");
        check(LiveDisplay.select("off","200",null).fog().start() == 150, "manual");
        reject(() -> LiveDisplay.select("captured",null,null));
        reject(() -> LiveDisplay.select("on","captured",null));
        reject(() -> LiveDisplay.select("on","65537",saved));
        reject(() -> LiveDisplay.select("auto",null,saved));
        reject(() -> new LiveDisplay(-.1f,0,0,fog));
        reject(() -> new LiveDisplay.Fog(35,34,false,0,1,0,0,0));
        var clear = LiveDisplay.Fog.CLEAR;
        check(LiveDisplay.Fog.fromGame(1,3,false,null,.2f) == clear, "missing color");
        check(LiveDisplay.Fog.fromGame(1,3,false,new float[]{1,Float.NaN,0},0) == clear, "bad color");
        check(LiveDisplay.Fog.fromGame(1,3,false,new float[]{1,1,0,Float.NaN},0) == clear, "bad alpha");
        check(LiveDisplay.Fog.fromGame(0,Float.MIN_VALUE,true,new float[4],0) == clear, "subnormal");
        check(LiveDisplay.Fog.fromGame(-Float.MAX_VALUE,Float.MAX_VALUE,true,new float[4],0) == clear, "overflow");
        check(LiveDisplay.Fog.fromGame(-1,32,true,new float[]{.6f,1,.8f,.9f},.15f).equals(fog), "good fade");
        capture(saved);
        grade(saved);
        grade(new LiveDisplay(0,0,1,LiveDisplay.Fog.CLEAR));
        System.out.println("PASS captured fog and 32768 premultiplied daylight pixels");
    }
}
