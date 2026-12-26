package dev.spectralgi;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Sparse directional light in the camera plane. No game or native code. */
public final class StarGuideTest {
    static final int W = 19, H = 15, N = 3*W*H, CENTRE = 3*(7*W+9);
    static final float[] FILM = new float[N];
    static final FilmImage RAW = new FilmImage(W,H,3,FILM);

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void close(double value, double reference) {
        check(Math.abs(value-reference) <= .0015*reference+1e-7, value+" vs "+reference);
    }

    static void encode(Path film, float... data) throws IOException {
        try (var out = new DataOutputStream(Files.newOutputStream(StarGuide.companion(film)))) {
            out.writeInt(0x53475354);
            out.writeInt(1);
            out.writeInt(W);
            out.writeInt(H);
            out.writeInt(Arrays.hashCode(FILM));
            out.writeInt(Arrays.hashCode(data));
            out.writeInt(data.length);
            for (float x : data) out.writeFloat(x);
        }
    }

    static void invalid(Path film) throws IOException {
        try {
            StarGuide.read(film,RAW);
            throw new AssertionError("Accepted invalid star file");
        } catch (IOException expected) {}
    }

    static void box(Path film) throws IOException {
        // Tilted ellipse overlapping two copies of itself. Integrate in a
        // box: the sum over pixels equals the four-sigma truncated Gaussian.
        encode(film,.5f,9.75f,7.37f,21,4,10,1,2,0, 9.75f,7.37f,21,4,10,0,1,4);
        var stars = StarGuide.read(film,RAW);
        float[] baseline = new float[N], albedo = new float[N], normal = new float[N];
        var layer = stars.project(albedo,normal);
        layer.restore(baseline);
        double energy = 2*Math.PI*(1-Math.exp(-8))/Math.sqrt(21*10-16);
        double[] sum = new double[3];
        for (int i = 0; i < N; i++) sum[i%3] += baseline[i];
        close(sum[0],energy);
        close(sum[1],3*energy);
        close(sum[2],4*energy);
        // A black roof has a normal. A surface with a vanishing averaged
        // normal can still have nonzero albedo. Protect mixed edges too.
        normal[CENTRE+2] = -1;
        albedo[CENTRE+3] = .0001f;
        var split = stars.project(albedo,normal);
        var input = FloatBuffer.wrap(baseline.clone());
        split.remove(input);
        check(input.get(CENTRE) == baseline[CENTRE] && baseline[CENTRE] > 0,"roof");
        check(input.get(CENTRE+3) == baseline[CENTRE+3] && baseline[CENTRE+3] > 0,"mixed edge");
        check(Math.abs(input.get(CENTRE-3*W+1)) < 1e-6,"open sky");
        split.restore(input.array());
        for (int i = 0; i < N; i++) close(input.get(i),baseline[i]);
        Arrays.fill(normal,1);
        check(stars.project(albedo,normal) == null,"unbroken roof");
        stars.write(film,FILM);
        check(StarGuide.read(film,RAW) != null,"write and replace");
    }

    static void disk(Path film) throws IOException {
        // Product of two circular Gaussians, with the star wholly inside
        // the film filter at the centre of the pixel.
        encode(film,1.5f,9.5f,7.5f,100,0,100,1,1,1);
        var stars = StarGuide.read(film,RAW);
        float[] a = new float[N];
        stars.project(a,a).restore(a);
        double f = 2/(1.5*1.5), k = 50+f;
        close(a[CENTRE],f*(-Math.expm1(-k*.16))/(k*(-Math.expm1(-2))));
        check(a[CENTRE+6] == 0 && a[CENTRE+3] == a[CENTRE-3],"finite disk");
    }

    public static void main(String[] args) throws Exception {
        Path folder = Files.createTempDirectory(Path.of("."),"stars-");
        Path film = folder.resolve("frame.a.exr"), side = StarGuide.companion(film);
        try {
            check(side.equals(StarGuide.companion(folder.resolve("frame.a.aov"))),"AOV companion");
            check(StarGuide.read(film,RAW) == null,"missing guide");
            box(film);
            disk(film);
            FILM[2] = -1;
            check(StarGuide.read(film,RAW) == null,"wrong raw frame");
            FILM[2] = 0;
            check(StarGuide.read(film,new FilmImage(H,W,3,FILM)) == null,"wrong dimensions");
            byte[] b = Files.readAllBytes(side);
            b[b.length-1] ^= 1;
            Files.write(side,b);
            invalid(film);
            encode(film,.5f,1,2,3,4,5,6,7,Float.NaN);
            invalid(film);
            encode(film,.5f,1);
            invalid(film);
            Files.write(side, Arrays.copyOf(b,10));
            invalid(film);
        } finally {
            Files.deleteIfExists(side);
            Files.delete(folder);
        }
        System.out.println("PASS stellar footprints, energy, visibility, stale and corrupt files");
    }
}
