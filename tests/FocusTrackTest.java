package dev.spectralgi;

import dev.spectralgi.api.Lens;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;

/** No GPU or Minecraft required. */
public final class FocusTrackTest {
    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        Path f=Files.createTempFile("focus", ".txt");
        try {
            check(!FocusTrack.load(f).active(), "empty track");
            Files.writeString(f, "# seconds and axial distance\n.5 1\n1.5 8 # far\n");
            FocusTrack track=FocusTrack.load(f);
            check(track.distance(0)==1 && track.distance(2)==8, "endpoint hold");
            check(Math.abs(track.distance(1)-16./9)<1e-6, "focus interpolation");
            Files.writeString(f, "0 5\n1 10\n1.01 1000\n2 1000\n2.2 1\n");
            track=FocusTrack.load(f);
            for(int i=0;i<2200;i++) {
                float t=i*.001f, d=track.distance(t);
                check(d>=1 && d<=1000, "overshoot");
                if(t>=1.01f && t<=2) check(d==1000, "focus hold");
                check(t>2 || track.distance((i+1)*.001f)>=d || i==2000,"monotonicity");
            }
            for(String s:new String[]{"0 3\n0 4","1 5\n0 2","0 NaN","0 Infinity","-1 3","7 0","1 1 1","inf 1"}) {
                Files.writeString(f,s);
                try {FocusTrack.load(f);throw new AssertionError("Accepted "+s);}
                catch(IOException expected) {}
            }
        } finally { Files.deleteIfExists(f); }
        for(int blades:new int[]{0,3,5,16}) {
            var s=OfflineSettings.photo();
            var pin=s.toNative(17);
            check(pin.length==27,"legacy settings");
            var cp=RenderCheckpoint.start(s,42,38,"film");
            check(cp.signature.equals(RenderCheckpoint.start(s.copy(),42,38,"film").signature),"pinhole round-trip");
            s.lens=new Lens(1.7f,2.8f,55,blades,-31,.5f);
            check(!cp.signature.equals(RenderCheckpoint.start(s,42,38,"film").signature),"lens signature");
            check(s.copy().lens.equals(s.lens),"lens round-trip");
            float[] a=s.toNative(17,3.5f);
            check(a.length==34 && a[33]==3.5f && Arrays.equals(Arrays.copyOf(a,27),pin),"native prefix");
            check(Math.abs(s.lens.focalLength(.4,1.5)-(1./(1.2/55+1./1700)))<1e-6,"focal length");
        }
        for(String k:new String[]{"focusDistance","fNumber","sensorWidth","apertureBlades","bladeAngle","squeeze"}) {
            var p=new Properties();
            p.setProperty(k,"-700");
            try {OfflineSettings.load(p);throw new AssertionError("Accepted "+k);}
            catch(IllegalArgumentException expected) {}
        }
        System.out.println("PASS focus track, optical power and job settings");
    }
}
