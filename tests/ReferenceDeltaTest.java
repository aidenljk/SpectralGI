import dev.spectralgi.NativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/** An exact film can survive a repeated upload, but must never blend two atlas revisions. */
public final class ReferenceDeltaTest {
    private static final int W = 64, H = 40;
    private static ByteBuffer buffer(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    private static final ByteBuffer FILM = buffer(W * H * 16);

    private static double draw(int flags, int age, float eyeX) {
        float[] c = new float[32];
        c[0] = eyeX; c[1] = 1; c[4] = -1; c[6] = 1; c[11] = -1;
        c[12] = .45f; c[13] = (float) W / H;
        c[14] = 1; c[15] = .2f; c[17] = 1; c[23] = 96; c[26] = age * .2f; c[27] = 1;
        NativeBridge.render(0,W,H,c,flags,4,0);
        NativeBridge.readLinear(FILM.clear());
        if (NativeBridge.historyLength() != age) throw new AssertionError("age " + NativeBridge.historyLength() + " expected " + age);
        double sum = 0;
        for (int i = 0; i < W * H; ++i) {
            if (FILM.getFloat(16*i+12) != age) throw new AssertionError("stale pixel " + i);
            for (int k = 0; k < 3; ++k) sum += FILM.getFloat(16*i+4*k);
        }
        if (!(sum >= 0 && Double.isFinite(sum))) throw new AssertionError("invalid film " + sum);
        return sum / (W*H);
    }

    private static void check(int flags, boolean large) {
        NativeBridge.reset();
        final int width=large?1031:3, height=large?1152:3, w=width-1, h=height-1;
        ByteBuffer atlas = buffer(4*width*height), patch = buffer(4*w*h), plane = buffer(200);
        while (atlas.hasRemaining()) atlas.putInt(-1);
        while (patch.hasRemaining()) patch.putInt(-1);
        NativeBridge.atlas(width,height,atlas.flip());
        for (int face = 0; face < 2; ++face) {
            float e = face == 0 ? 8 : 2;
            for (int i = 0; i < 4; ++i)
                plane.putFloat(i >= 2 ? e : -e).putFloat(3 * face).putFloat((i == 0 || i == 3) == (face == 0) ? -e : e)
                     .putFloat(face == 0 ? .5f : .15f).putFloat(large ? .95f : .5f).putInt(-1);
            plane.putInt(face == 0 ? 0 : 5 | (24 << 8));
        }
        NativeBridge.section(0,0,0,plane.flip(),2);
        draw(flags,1,0);
        NativeBridge.atlasRegion(1,0,w,h,patch.flip());
        NativeBridge.section(0,0,0,plane.rewind(),2);
        double light = draw(flags,2,0);
        // Test trimming a single changed row and sampling the last of five large DMA slabs.
        if (large) {
            for (int i=0;i<patch.capacity();i+=4) patch.putInt(i,0xff303030);
        } else patch.putInt(8,0xff303030);
        NativeBridge.atlasRegion(1,0,w,h,patch);
        if (large) for (int i=0;i<patch.capacity();i+=4) patch.putInt(i,-1);
        double dark = draw(flags,1,0);
        if (large) for (int i=0;i<patch.capacity();i+=4) patch.putInt(i,0xff303030);
        NativeBridge.atlasRegion(1,0,w,h,patch);
        draw(flags,2,0);
        draw(flags,1,.05f);
        System.out.printf(Locale.ROOT, "flags %d white %.6f gray %.6f%n",flags,light,dark);
        if (!(dark > 0 && dark < .25*light)) throw new AssertionError("texture edit lost");
    }

    public static void main(String[] args) {
        NativeBridge.load();
        try {
            for (int flags : new int[]{37,37 | NativeBridge.SPECTRAL_WALK}) {
                check(flags,false);
                check(flags,true);
            }
        } finally { NativeBridge.close(); }
        System.out.println("PASS reference atlas invalidation and duplicate uploads");
    }
}
