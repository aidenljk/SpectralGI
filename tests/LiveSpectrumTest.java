import dev.spectralgi.NativeBridge;
import dev.spectralgi.api.GraphicsProgram;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** A neutral reflector and a finite lamp. Test signed colour, the live emitter CDF,
 *  MIS, shader changes, and RGB to wavelength to RGB state transitions. */
public final class LiveSpectrumTest {
    static final int W=96, H=64, N=W*H;
    static final int REFERENCE=1|4|32, SPECTRAL=REFERENCE|NativeBridge.SPECTRAL_WALK;
    static final ByteBuffer FILM=bytes(N*16);

    static ByteBuffer bytes(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void plate(ByteBuffer b,float y,float span,boolean floor) {
        for(int i=0;i<4;i++) b.putFloat(i>=2?span:-span).putFloat(y).putFloat((i==0||i==3)==floor?-span:span)
                .putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(floor?0:5|(24<<8));
    }
    static float[] camera(String program) {
        float[] c=new float[32];
        c[1]=1.7f; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.55f; c[13]=(float)W/H;
        c[15]=1; c[18]=25; c[23]=100; c[27]=1;
        return program.isEmpty()?c:GraphicsProgram.compile("spectralgi 1\n"+program).apply(c);
    }
    static double[] read(String what, int expected, boolean divide) {
        double[] rgb=new double[3];
        for(int i=0;i<N;i++) {
            float n=FILM.getFloat(16*i+12);
            if(n!=expected) throw new AssertionError(what+" history "+n+" wanted "+expected);
            for(int k=0;k<3;k++) rgb[k]+=FILM.getFloat(16*i+4*k)/(divide?n:1)/N;
        }
        System.out.printf(Locale.ROOT,"%s n=%d RGB %.6f %.6f %.6f%n",what,expected,rgb[0],rgb[1],rgb[2]);
        return rgb;
    }
    static double[] reference(String shader) {
        var c=camera(shader);
        float[] settings={0,3,1,1,0,8,1,1,1,1,0,0,1,0,.012f,.5f,0,147,0,.05f,.75f,.3f,0};
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        for(int i=0;i<16;i++) NativeBridge.offlineRender(16,0,0,W,H);
        NativeBridge.offlineRead(FILM,null,null,null,null);
        return read("Photo",256,true);
    }
    static double[] live(String what,String shader,int flags,int frames) {
        float[] c=camera(shader);
        for(int i=0;i<frames;i++) NativeBridge.render(0,W,H,c,flags,6,0);
        NativeBridge.readLinear(FILM);
        return read(what,frames,false);
    }
    static void match(String label,double[] a,double[] b,double scale,double tolerance) {
        for(int k=0;k<3;k++) if(!(Math.abs(a[k]-scale*b[k])<tolerance))
            throw new AssertionError(label+" channel "+k+" got "+a[k]+" wanted "+scale*b[k]);
    }
    public static void main(String[] args) {
        NativeBridge.load();
        try {
            NativeBridge.reset(); NativeBridge.offlineReset();
            ByteBuffer atlas=bytes(4).putInt(0,0xffbcbcbc);
            NativeBridge.atlas(1,1,atlas); NativeBridge.offlineAtlas(1,1,atlas);
            ByteBuffer b=bytes(200);
            plate(b,0,10,true); plate(b,3,1.4f,false);
            NativeBridge.section(0,0,0,b.flip(),2); NativeBridge.offlineSection(0,0,0,b.rewind(),2);
            String green="spectrum=exp(-pow((lambda-535)/19,2))";
            var white=reference("");
            var narrow=reference(green);
            if(!(white[1]>.2 && narrow[1]>.05 && narrow[2]<0)) throw new AssertionError("test scene");
            var rgb=live("RGB","",REFERENCE,96);
            match("live",live("Packet","",SPECTRAL,96),white,1,.008);
            match("MIS",live("BSDF only","",SPECTRAL|64,192),white,1,.009);
            if(GraphicsProgram.compile("spectralgi 1\n"+green).requiresSpectralWalk())
                match("automatic",live("Auto",green,REFERENCE,128),narrow,1,.004);
            match("filter",live("Grey","spectrum=.4",SPECTRAL,96),white,.4,.006);
            match("narrow band",live("Green",green,SPECTRAL,128),narrow,1,.004);
            match("switch",live("Back to RGB","",REFERENCE,96),rgb,1,.009);
            match("switch",live("Restore packet","",SPECTRAL,96),white,1,.008);
            NativeBridge.section(0,0,0,b.rewind(),1);
            match("delete",live("Removed lamp","key=0\nsky=0",SPECTRAL,16),white,0,1.e-5);
            System.out.println("PASS live wavelength transport and state transitions");
        } finally {
            NativeBridge.offlineClose();
            NativeBridge.close();
        }
    }
}
