package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.HullTrack;
import java.util.Arrays;

/** Trajectory, camera ABI, floating origin and time interpolation without Minecraft. */
public final class BoatTrailTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void close(float a, float b) {
        check(Math.abs(a-b) < 1.e-5f, a+" != "+b);
    }
    private static void bad(Runnable action) {
        try { action.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Invalid track accepted");
    }
    public static void main(String[] args) {
        var t = new BoatTrail();
        long tick = 900000000L;
        double origin = 29_999_960;
        double v = .35;
        for (int i = 0; i < 135; i++) {
            if (i%5==1 || i%5==2) continue;
            t.record(43,tick+i,origin+i*v,origin+.25,origin+(i+1)*v,origin+.25,64);
        }
        var a = t.at(tick+134,.25f,origin,origin);
        check(a.size()==8,"history cap");
        close(a.interval(),.3f);
        close(a.age(),0);
        float[] points=a.positions();
        for (int i=0;i<8;i++) {
            close(points[2*i],(float)((134.25-42+6*i)*v));
            close(points[2*i+1],.25f);
        }
        points[1]=50;
        close(a.positions()[1],.25f);
        close(t.at(tick+135,.5f,origin,origin).age(),.025f);
        check(t.at(tick+177,0,origin,origin)==null,"expired hull");
        check(t.at(tick+134,.25f,origin,origin)==null,"stale after expiry");
        // Switching hulls, jumps, long dropouts and dimension changes
        // must not create a fictitious segment between positions.
        t.record(1,0,0,0,.25,0,63);
        check(t.at(0,0,0,0)==null,"zero interval");
        close(t.at(0,.1f,0,0).interval(),.005f);
        t.record(2,1,20,1,20,1,63);
        check(t.at(1,.5f,0,0)==null,"switched to stationary");
        t.record(2,2,20,1,20.2,1,63);
        t.record(2,3,26,0,26.2,0,63);
        close(t.at(3,.8f,0,0).positions()[0],26);
        t.record(2,10,27,0,27.2,0,63);
        close(t.at(10,.9f,0,0).positions()[0],27);
        t.record(2,11,27.2,0,100,0,63);
        check(t.at(11,.8f,0,0)==null,"teleport");
        t.reset();
        check(!t.follows(2,11),"reset");
        float[] legacy = new float[128];
        check(Arrays.equals(legacy,Environment.from(legacy).clearHull().snapshot()),"legacy layout");
        float[] camera = Environment.from(legacy).waves(true,1).whitecaps(.5f).convection(true)
                .cloudDisplacement(4,5).lightning(1,20,10,80,1,30).impact(2,3,4,.5f,2).hull(a).snapshot();
        var recorded = Environment.from(camera);
        check(Arrays.equals(a.positions(),recorded.hull().positions()),"round trip");
        var shifted = recorded.translateEvents(-64,128).snapshot();
        close(shifted[57],-63);
        close(shifted[59],138);
        close(shifted[64],-62);
        close(shifted[66],132);
        close(recorded.hull().positions()[0],a.positions()[0]-64);
        close(recorded.hull().positions()[15],128.25f);
        check(recorded.convection() && recorded.cloudDisplacementX()==4,"wind/sky");
        recorded.clearImpacts();
        check(recorded.hull()!=null,"cleared hull with point impacts");
        float[] shortTrack = recorded.hull(new HullTrack(63,.5f,.1f,1,0,1,2,3)).snapshot();
        check(Environment.from(shortTrack).hull().size()==2,"short track");
        for (int i=148;i<160;i++) check(shortTrack[i]==0,"stale track tail");
        check(recorded.clearHull().hull()==null,"clear hull");
        bad(()->new HullTrack(0,0,.1f,1,2));
        bad(()->new HullTrack(0,0,.1f,1,0,2));
        bad(()->new HullTrack(0,0,.1f,1,new float[18]));
        bad(()->new HullTrack(0,0,.4f,1,1,2,3,4));
        bad(()->new HullTrack(0,0,.1f,1,1,2,3,Float.NaN));
        for(int i=139;i<160;i++) {
            float[] corrupt=camera.clone();
            corrupt[i]=Float.NaN;
            bad(()->Environment.from(corrupt));
        }
        for(float count:new float[]{1,1.5f,4.5f,9,-1,Float.MAX_VALUE}) {
            float[] corrupt=camera.clone();
            corrupt[139]=count;
            bad(()->Environment.from(corrupt));
        }
        shortTrack[159]=1;
        bad(()->Environment.from(shortTrack));
        System.out.println("PASS interpolated hull, skips, expiry, rebase, switching, pressure ABI and validation");
    }
}
