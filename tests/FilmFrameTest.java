import dev.spectralgi.FilmFrame;
import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class FilmFrameTest {
    static final int W = 113, H = 73, N = W*H;
    static final int PLAIN = 12 + 52*N, RR = 152 + 68*N;

    static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    static float[] data(int n) {
        float[] plane = new float[n];
        for (int i = 0; i < n; ++i) plane[i] = i * .07f - .337f;
        return plane;
    }

    static void reject(Path file, byte[] bytes) throws Exception {
        Files.write(file, bytes);
        try { FilmFrame.read(file); throw new AssertionError("Accepted damaged AOV"); }
        catch (IOException expected) {}
    }

    public static void main(String[] args) throws Exception {
        Path file = Files.createTempFile(Path.of("."), "aov-", ".tmp");
        try {
            float[] base = data(32);
            float[] full = GraphicsProgram.compile("spectralgi 1\nsensor=vec3(1,0,0)\npost=-tap(uv).y").apply(base);
            for (boolean rr : new boolean[]{false,true}) for (boolean extra : new boolean[]{false,true}) {
                float[] c = extra ? (rr ? Environment.from(full).whitecaps(1.25f).snapshot() : full) : rr ? base : null;
                FilmFrame a = new FilmFrame(W,H,1.5f,data(3*N),data(3*N),data(3*N),
                        extra ? data(4*N) : null,.75f,.2f,c,rr ? data(4*N) : null);
                a.write(file);
                FilmFrame b = FilmFrame.read(file);
                check(b.w()==W && b.h()==H && FilmFrame.exposureOf(file)==1.5f);
                check(rr == b.jittered() && rr == FilmFrame.completeRr(file));
                check(!rr || b.jx()==a.jx() && b.jy()==a.jy());
                check(Arrays.equals(b.beauty(),a.beauty()) && Arrays.equals(b.specRough(),a.specRough()));
                check(Arrays.equals(b.motion(),extra ? a.motion() : new float[4*N]));
                check(Arrays.equals(b.camera(),c) && b.program().isEmpty()!=extra);
                byte[] bytes = Files.readAllBytes(file);
                int end = rr ? RR : PLAIN;
                check(bytes.length == end + (extra ? 8+4*c.length : 0));
                var raw = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                check(raw.getFloat(12) == a.beauty()[0]);
                if (rr) check(raw.getInt(PLAIN) == 0x31305252 && raw.getFloat(PLAIN+12)==base[0]);
                try {
                    new FilmFrame(W,H,1,new float[1],a.albedo(),a.normal(),null,0,0,null,null).write(file);
                    throw new AssertionError("Partial frame published");
                } catch (IOException expected) { check(Arrays.equals(bytes,Files.readAllBytes(file))); }
                reject(file, Arrays.copyOf(bytes,bytes.length-1));
                reject(file, Arrays.copyOf(bytes,bytes.length+1));
                if (extra) {
                    raw.putFloat(end+8,rr ? 42f : Float.NaN);
                    reject(file, bytes);
                }
                raw.putInt(0, Integer.MAX_VALUE);
                reject(file, Arrays.copyOf(bytes,12));
            }
            System.out.println("PASS film planes, legacy plain and RR01, CAM1, damaged frames, atomic output");
        } finally { Files.deleteIfExists(file); }
    }
}
