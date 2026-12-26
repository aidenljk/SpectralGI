import dev.spectralgi.NativeBridge;
import dev.spectralgi.FilmImage;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** An extremely dim uniform field drives the automatic meter to its
 * ceiling. Exposure compensation and manual gain must still work. */
public final class ExposureTest {
    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }

    static double gain(float[] camera, int frames) {
        for (int i=0; i<frames; i++) NativeBridge.render(0,64,48,camera,13,4,0);
        return NativeBridge.exposure();
    }

    static void close(double actual, double expected) {
        if (!(Math.abs(actual/expected-1) < .001))
            throw new AssertionError(actual + " vs " + expected);
    }

    // The same linear value goes through a live pixel, an adjacent post
    // tap and the photographic path. The meter and EXR stay scene linear.
    static void night(float[] base) {
        int w = 64, h = 48, i = (h/2)*w+w/2;
        var pixels = bytes(w*h*4);
        var raw = bytes(w*h*16);
        NativeBridge.look(.35f, .7f);
        for (boolean perceptual : new boolean[]{false, true}) {
            int legacy = -1;
            for (int mode=0; mode<4; mode++) {
                float[] c = Environment.from(base).perceptualDisplay(perceptual)
                        .moonPhase((mode&1)!=0 ? 4 : -1).stellarSky((mode&2)!=0).snapshot();
                c[27] = 100;
                if (mode == 3) c = GraphicsProgram.compile(
                        "spectralgi 1\nsky = 0.00001\nkey = 0\npost = tap(uv+texel)").apply(c);
                gain(c, 4);
                NativeBridge.readback(pixels);
                NativeBridge.readLinear(raw);
                float[] rgb = new float[3];
                for (int ch=0; ch<3; ch++) {
                    rgb[ch] = raw.getFloat(16*i+4*ch);
                    close(rgb[ch], 1e-5);
                }
                int expected = new FilmImage(1,1,3,rgb).develop(c[27],c,true).getRGB(0,0);
                for (int ch=0; ch<3; ch++) {
                    int actual = pixels.get(i*4+ch)&255;
                    int target = expected>>(16-8*ch)&255;
                    if (Math.abs(actual-target)>1)
                        throw new AssertionError("Live vs photo "+mode+" "+actual+" vs "+target);
                }
                int green = pixels.get(i*4+1)&255;
                if (mode==0) legacy=green;
                else if (green<legacy+6) throw new AssertionError("Lost shadows "+green+" vs "+legacy);
            }
        }
    }

    // Moonlit snow and warm lamp light can end up at the same meter
    // reading. Only the former should take the extended night tint.
    static void adaptation(float[] base) {
        float[] c = Environment.from(base).moonPhase(0).stellarSky(true)
                .perceptualDisplay(false).darkAdaptation(true).moonDiameter(1.25f)
                .exposure(0, 40).snapshot();
        if (Environment.from(base).darkAdaptation() || !Environment.from(c).darkAdaptation())
            throw new AssertionError("Bad development flags");
        float[] old = Environment.from(c).darkAdaptation(false).snapshot();
        float[] snow = {.004f,.004f,.004f}, lamp = {.007f,.004f,.0015f};
        float[] out = new float[3];
        // Remove the post program from the calibration input.
        c = java.util.Arrays.copyOf(c, Environment.parameterCount(c));
        old = java.util.Arrays.copyOf(old, Environment.parameterCount(old));
        NativeBridge.developImage(snow,1,1,40,0,.7f,out,old);
        for (float x : out) close(x,.16);
        NativeBridge.developImage(snow,1,1,40,0,.7f,out,c);
        if (!(out[2] > 1.25f*out[0])) throw new AssertionError("Moonlight still neutral");
        NativeBridge.developImage(lamp,1,1,40,0,.7f,out,c);
        for(int ch=0; ch<3; ch++) close(out[ch],40*lamp[ch]);
        // The same display white at much higher scene intensity stays neutral.
        NativeBridge.developImage(new float[]{.16f,.16f,.16f},1,1,1,0,.7f,out,c);
        for(float x : out) close(x,.16);
        for(boolean tap : new boolean[]{false,true}) {
            String post = tap ? "\npost = tap(uv+texel)" : "";
            float[] cam = GraphicsProgram.compile("spectralgi 1\nsky = 0.004\nkey = 0"+post).apply(c);
            NativeBridge.look(0,.7f);
            gain(cam,8);
            var rgb=bytes(64*48*4);
            NativeBridge.readback(rgb);
            int i=(24*64+32)*4;
            int target=new FilmImage(1,1,3,snow).develop(40,cam,true).getRGB(0,0);
            for(int ch=0; ch<3; ch++) {
                int observed=rgb.get(i+ch)&255, expected=target>>(16-8*ch)&255;
                if(Math.abs(observed-expected)>1)
                    throw new AssertionError("Night colour "+tap+" "+observed+" vs "+expected);
            }
        }
    }

    static void daylight(float[] base) {
        float[] plain=java.util.Arrays.copyOf(base,32);
        plain[12]=.00015f;  // subpixel jitter sees the same sky radiance
        var env=Environment.from(plain).sky(true,2.2f).sun(0,.8660254f,.5f,1,0)
                .exposure(0,1).daylightBalance(true).darkAdaptation(true).moonDiameter(1.25f);
        if(Environment.from(base).daylightBalance() || !Environment.from(env.snapshot()).daylightBalance())
            throw new AssertionError("Daylight option lost when adding the moon");
        float[] high=env.snapshot();
        float[] low=Environment.from(high).sun(.99f,.12f,0,.6f,0).snapshot();
        float[] off=Environment.from(high).daylightBalance(false).snapshot();
        float[] pack=GraphicsProgram.compile("spectralgi 1\nkey=value").apply(high);
        float[] tap=GraphicsProgram.compile("spectralgi 1\npost=tap(uv)").apply(high);
        float[] card={.15822f,.18f,.1737f};
        float y=card[0]*.2126f+card[1]*.7152f+card[2]*.0722f;
        for(float[] c:new float[][]{off,low,pack,high,tap}) {
            float[] out=new float[3];
            NativeBridge.developImage(card,1,1,1,0,0,out,c);
            for(int i=0;i<3;i++) close(out[i],c==high || c==tap?y:card[i]);
        }
        // Check both the main display pass and nonlocal reads of the sky.
        int n=64*48,i=24*64+32;
        ByteBuffer pixels=bytes(n*4),raw=bytes(n*16);
        NativeBridge.look(0,0);
        float[] unchanged=null;
        for(float[] c:new float[][]{off,high,tap}) {
            gain(c,4);
            NativeBridge.readback(pixels);
            NativeBridge.readLinear(raw);
            float[] rgb={raw.getFloat(i*16),raw.getFloat(i*16+4),raw.getFloat(i*16+8)};
            if(unchanged==null) unchanged=rgb.clone();
            int expected=new FilmImage(1,1,3,rgb).develop(1,c,false).getRGB(0,0);
            for(int ch=0;ch<3;ch++) {
                close(rgb[ch],unchanged[ch]);
                int actual=pixels.get(i*4+ch)&255,target=(expected>>(16-8*ch))&255;
                if(Math.abs(actual-target)>1) throw new AssertionError("Daylight "+actual+" vs "+target);
            }
        }
    }
    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        NativeBridge.load();
        try {
            NativeBridge.reset();
            NativeBridge.atlas(1,1,bytes(4).putInt(0,-1));
            var q=bytes(100);
            for (int i=0; i<4; i++)
                q.putFloat(i<2 ? 0:16).putFloat(1).putFloat(i==0||i==3 ? 0:16)
                        .putFloat(.5f).putFloat(.5f).putInt(-1);
            NativeBridge.section(0,4,0,q.putInt(0).flip(),1);
            float[] c=new float[32];
            c[0]=c[2]=8; c[1]=90; c[4]=1; c[6]=-1; c[11]=-1;
            c[12]=.65f; c[13]=4.f/3; c[23]=100;
            c=Environment.from(c).sky(true,2.2f).sun(0,-1,0,0,0).night(0,0).snapshot();
            c=GraphicsProgram.compile("spectralgi 1\nsky = 0.00001\nkey = 0").apply(c);
            double base=gain(c,8);
            close(base,128);
            c[26]=1;
            double next=gain(c,1);
            close(next,base*Math.pow(2,.035));
            double raised=gain(c,215);
            close(raised,2*base);
            c[26]=-1;
            double lower=gain(c,128);
            close(lower,.5*base);
            c[27]=.371f;
            close(gain(c,2),c[27]);
            System.out.printf("Dark field %.4f first %.4f +1 EV %.4f -1 EV %.4f%n",base,next,raised,lower);
            night(c);
            adaptation(c);
            daylight(c);
            System.out.println("PASS exposure range, compensation, manual gain, night and daylight display");
        } finally { NativeBridge.close(); }
    }
}
