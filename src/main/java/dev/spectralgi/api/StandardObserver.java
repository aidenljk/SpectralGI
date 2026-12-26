package dev.spectralgi.api;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.DoubleUnaryOperator;

/**
 * The default detector, also usable outside the game. The 1 nm CIE 1931 two-degree
 * functions are linearly interpolated. Wavelengths are in nm. The RGB primaries
 * are linear sRGB, balanced to make an equal-energy spectrum white.
 *
 * <p>Use {@link RayBatch.Result#observer()} on traced paths. Its coefficients
 * already include a graphics pack's sensor expression, if present. Calling
 * this observer on those three values again would count the detector twice.
 */
public final class StandardObserver {
    public static final int MIN_NM = 360, MAX_NM = 830;
    private static final Xyz ZERO = new Xyz(0, 0, 0);
    private static final Xyz[] NODES = load();
    private static final Rgb WHITE = transform(integrateXyz(nm -> 1));

    private StandardObserver() {}

    /** Unnormalized tristimulus functions or their integrals. */
    public record Xyz(double x, double y, double z) {}
    /** Signed linear components. Spectral lines can fall outside the display gamut. */
    public record Rgb(double r, double g, double b) {}

    /** The point response. Finite wavelengths outside the table have zero sensitivity. */
    public static Xyz xyz(double nm) {
        if (!Double.isFinite(nm)) throw new IllegalArgumentException("Nonfinite wavelength");
        if (nm < MIN_NM || nm > MAX_NM) return ZERO;
        int i = (int) nm - MIN_NM;
        double f = nm - (int) nm;
        Xyz a = NODES[i];
        if (f == 0) return a;
        Xyz b = NODES[i + 1];
        return new Xyz(a.x + f * (b.x - a.x), a.y + f * (b.y - a.y), a.z + f * (b.z - a.z));
    }

    /** RGB weight per nm. Sum radiance times this response times the integration weight. */
    public static Rgb rgb(double nm) {
        return balanced(xyz(nm));
    }

    /** Integrate a finite, smooth spectral distribution with two Gauss nodes per nm.
     * For discrete lines of known integrated power, sum their individual {@link #rgb} responses. */
    public static Rgb integrate(DoubleUnaryOperator spectrum) {
        return balanced(integrateXyz(spectrum));
    }

    private static Xyz integrateXyz(DoubleUnaryOperator spectrum) {
        Objects.requireNonNull(spectrum);
        double x = 0, y = 0, z = 0;
        for (int i = MIN_NM; i < MAX_NM; ++i) {
            for (int side = -1; side <= 1; side += 2) {
                double nm = i + .5 + side * (.5 / Math.sqrt(3));
                double weight = .5 * spectrum.applyAsDouble(nm);
                if (!Double.isFinite(weight)) throw new IllegalArgumentException("Nonfinite spectral value");
                Xyz o = xyz(nm);
                x += weight * o.x;
                y += weight * o.y;
                z += weight * o.z;
            }
        }
        return new Xyz(x, y, z);
    }

    private static Rgb balanced(Xyz xyz) {
        Rgb v = transform(xyz);
        return new Rgb(v.r / WHITE.r, v.g / WHITE.g, v.b / WHITE.b);
    }

    private static Rgb transform(Xyz v) {
        return new Rgb(3.2404542 * v.x - 1.5371385 * v.y - .4985314 * v.z,
                -.969266 * v.x + 1.8760108 * v.y + .041556 * v.z,
                .0556434 * v.x - .2040259 * v.y + 1.0572252 * v.z);
    }

    private static Xyz[] load() {
        Xyz[] table = new Xyz[MAX_NM - MIN_NM + 1];
        var resource = StandardObserver.class.getResourceAsStream("/assets/spectralgi/CIE_xyz_1931_2deg.csv");
        if (resource == null) throw new ExceptionInInitializerError("Missing CIE observer data");
        try (var in = new BufferedReader(new InputStreamReader(resource, StandardCharsets.US_ASCII))) {
            for (int i = 0; i < table.length; ++i) {
                String line = in.readLine();
                String[] v = line == null ? new String[0] : line.split(",");
                if (v.length != 4 || Integer.parseInt(v[0]) != i + MIN_NM)
                    throw new IOException("Invalid observer row " + i);
                table[i] = new Xyz(Double.parseDouble(v[1]), Double.parseDouble(v[2]), Double.parseDouble(v[3]));
            }
            if (in.readLine() != null) throw new IOException("Unexpected observer rows");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        return table;
    }
}
