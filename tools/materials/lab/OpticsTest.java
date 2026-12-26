package dev.spectralgi.material;

import dev.spectralgi.api.StandardObserver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

import static dev.spectralgi.material.LabPreview.*;

/** CPU tests with no renderer session. Read optical constants from the original data file. */
final class OpticsTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }

    private record Index(String element, double wavelength, double n, double k) {
        static Index parse(String line) {
            String[] parts = line.split(",");
            return new Index(parts[0], Double.parseDouble(parts[1]) * 1000,
                    Double.parseDouble(parts[2]), Double.parseDouble(parts[3]));
        }
    }

    // Independent normal-incidence amplitude sum. r01 is real. r12 for
    // a complex substrate is rotated through the film's round trip.
    private static double airy(double nm, double n, double k, double film, double thickness) {
        double a = (1 - film) / (1 + film);
        double d = (film + n) * (film + n) + k * k;
        double real = (film * film - n * n - k * k) / d, imag = -2 * film * k / d;
        double angle = 4 * Math.PI * film * thickness / nm;
        double x = real * Math.cos(angle) - imag * Math.sin(angle);
        double y = real * Math.sin(angle) + imag * Math.cos(angle);
        return ((a + x) * (a + x) + y * y) / ((1 + a * x) * (1 + a * x) + a * a * y * y);
    }

    private static void metal(Path file) throws IOException {
        var data = Files.readAllLines(file).stream().skip(1).map(Index::parse).toList();
        double peak = 0;
        int count = 0;
        for (int m = 0; m < METALS.length; m++) {
            String element = METALS[m];
            var rows = data.stream().filter(row -> row.element.equals(element)).toList();
            int id = 230 + m;
            var setup = new Setup(id, Tint.reference(id), 6, 0, 0, 0, 0, 0, true, 0);
            for (int depth : new int[]{0, 117, 509}) {
                Program p = Program.compile(depth == 0 ? LabTake.EMPTY : "spectralgi 1\nfilm = vec3(" + depth + ", 1.46, 1)\n");
                var v = render(setup, p, 1, SAMPLES).probe(0, 0);
                int k = 0;
                // The host table resamples n and k on these nodes. Remove
                // the GGX peak factor. Tiny multiple returns remain.
                for (int nm = FIRST; nm <= 830; nm += 5) {
                    while (rows.get(k + 1).wavelength < nm) k++;
                    var lo = rows.get(k);
                    var hi = rows.get(k + 1);
                    double x = (nm - lo.wavelength) / (hi.wavelength - lo.wavelength);
                    check(x >= 0 && x <= 1, element);
                    double n = lo.n + x * (hi.n - lo.n), abs = lo.k + x * (hi.k - lo.k);
                    double exact = airy(nm, n, abs, 1.46, depth);
                    double got = v.channel(1, nm - FIRST) * 4 * Math.PI * Math.pow(.06, 4);
                    peak = Math.max(peak, Math.abs(exact - got));
                    count++;
                }
            }
        }
        System.out.printf(Locale.ROOT, "Fresnel / Airy peak-normalized, %d points, max abs %.9g%n", count, peak);
        check(peak < 8e-6 && count == 2280, "conductor response");
    }

    private static double waterFresnel(double c, double eta) {
        double root = Math.sqrt(eta * eta + c * c - 1);
        double s = (c - root) / (c + root);
        double p = (eta * eta * c - root) / (eta * eta * c + root);
        return .5 * (s * s + p * p);
    }

    // At normal view the water term can be isolated from a directly measured
    // dry response. The water interface must not inherit the metal brush axes.
    private static void waterLayer() {
        int count = 0;
        double worst = 0;
        for (int variant = 0; variant < 4; variant++) {
            boolean custom = variant >= 2;
            var pack = Program.compile("spectralgi 1\n" +
                    ((variant & 1) == 1 ? "anisotropy = vec3(.8,0,0)\n" : "") +
                    (custom ? "index = vec3(1.42 + .06*step(550,lambda),1.5,1.31)\n" : ""));
            double group = 0;
            for (int id : new int[]{230, 234, 237}) for (int angle : new int[]{0, 3, 31, 75}) {
                double c = Math.cos(Math.toRadians(angle)), vh = Math.sqrt(.5 * (1 + c));
                var setup = new Setup(id, Tint.reference(id), 47, 0, 0, 0, angle, 0, true, 0);
                var dryFrame = render(setup, pack, 1, 24);
                check(dryFrame.bands() == 24 && pack.unused(setup).equals(custom ? "index" : ""), "dry water stage");
                var dry = dryFrame.probe(0, 0);
                for (int amount : new int[]{43, 100}) {
                    var coated = new Setup(id, setup.tint(), 47, amount, 0, 0, angle, 0, true, 0);
                    var frame = render(coated, pack, 1, 24);
                    check(frame.bands() == (custom ? SAMPLES : 24) && pack.unused(coated).isEmpty(), "wet index");
                    var wet = frame.probe(0, 0);
                    double w = Math.round(2.55 * amount) / 255.;
                    double a = .011 + .47 * .47 * (.015 + .21 * (1 - w));
                    double denominator = 1 - vh * vh + a * a * vh * vh;
                    double ggx = a * a / (Math.PI * denominator * denominator);
                    double vis = .5 / (c + Math.sqrt(c * c + a * a * (1 - c * c)));
                    for (int j = 0; j < SAMPLES; j++) {
                        double x = (FIRST + j) * 1e-3;
                        double index = custom ? (FIRST + j < 550 ? 1.42 : 1.48) : 1.32432 + .0030457 / (x * x);
                        double t = (1 - waterFresnel(1, index)) * (1 - waterFresnel(c, index));
                        double expected = (1 - w + w * t) * dry.channel(1, j) + w * waterFresnel(vh, index) * ggx * vis * c;
                        double got = wet.channel(1, j);
                        group = Math.max(group, Math.abs(got - expected) / Math.max(1., expected));
                        count++;
                    }
                }
            }
            worst = Math.max(worst, group);
        }
        System.out.printf(Locale.ROOT, "Water over metals, %d spectral values, max scaled abs %.9g%n", count, worst);
        check(worst < 1e-5 && count == 45216, "outer water lobe");
    }

    private static void reciprocity() {
        double peak = 0;
        int count = 0;
        for (int id : new int[]{0, 8, 17, 21, 230, 231, 234, 237}) {
            for (int angle : new int[]{10, 37, 66, 79}) {
                double a = Math.toRadians(angle), nl = Math.cos(a);
                var x = new Setup(id, Tint.reference(id), 42, 0, id == 21 ? 80 : 0, 0, angle, 0, true, 0);
                var y = new Setup(id, x.tint(), 42, 0, x.pile(), 0, -angle, 0, true, 0);
                String base = "spectralgi 1\nbsdf = .8 + .1*angle.x\n";
                String reversed = "normal = vec3(" + (-Math.sin(a)) + ",0," + nl + ")\n";
                var l = render(x, Program.compile(base), 1, 24).probe(0, 0);
                var r = render(y, Program.compile(base + reversed), 1, 24).probe(0, 0);
                for (int j = 0; j < SAMPLES; j++) {
                    double f = l.channel(1, j) / nl, g = r.channel(1, j);
                    peak = Math.max(peak, Math.abs(f - g) / Math.max(1e-6, f + g));
                    count++;
                }
            }
        }
        System.out.printf(Locale.ROOT, "Reciprocal directional scattering, %d points, max relative %.9g%n", count, peak);
        check(peak < 2e-5, "reciprocity");
    }

    private static void integrate() {
        int count = 0;
        double max = 0;
        Program blank = Program.compile(LabTake.EMPTY);
        Program lamp = Program.compile("spectralgi 1\nilluminant = mix(value,blackbody(3290),source.z)\n");
        for (int id = 0; id < 40; id++) {
            Setup setup = Setup.defaults(id < 32 ? id : 230 + id - 32);
            for (Program p : new Program[]{blank, lamp}) {
                var frame = render(setup, p, 9, SAMPLES);
                for (int i : new int[]{1, 4, 7}) {
                    Probe probe = frame.probe(i, 4);
                    double[] rgb = new double[3];
                    for (int j = 0; j < SAMPLES; j++) {
                        double f = probe.channel(2, j) * (j == 0 || j == SAMPLES - 1 ? .5 : 1.);
                        var sensor = StandardObserver.rgb(j + FIRST);
                        rgb[0] += sensor.r() * f;
                        rgb[1] += sensor.g() * f;
                        rgb[2] += sensor.b() * f;
                    }
                    for (int c = 0; c < 3; c++) {
                        double value = probe.samples()[c];
                        check(value == frame.linear()[(36 + i) * 4 + c], "image vs point response");
                        max = Math.max(max, Math.abs(value - rgb[c]) / Math.max(1, Math.abs(value)));
                        count++;
                    }
                }
            }
        }
        System.out.printf(Locale.ROOT, "Independent observer, %d channels, max scaled abs %.9g%n", count, max);
        check(max < 1.e-6, "observer");
    }


    private static void bandSelection() {
        var sample = Setup.defaults(8);
        for (String source : new String[]{"spectrum", "reflectance"}) {
            var line = Program.compile("spectralgi 1\n" + source + " = exp(-pow((lambda-571)/.5,2))\n");
            var exact = render(sample, line, 7, SAMPLES);
            check(exact.probe(3, 3).channel(2, 571 - FIRST) > 0, "nonzero narrow line");
            for (int bands : new int[]{24, 64}) {
                var quick = render(sample, line, 7, bands);
                check(quick.bands() == SAMPLES && Arrays.equals(quick.linear(), exact.linear()), "narrow feature");
            }
        }
        double worst = 0;
        for (int wavelength : new int[]{369, 375, 449, 542, 708, 811}) {
            var lamp = Program.compile("spectralgi 1\nilluminant = exp(-pow((lambda-" + wavelength + ")/2,2))\n");
            for (int id : new int[]{1, 17, 30, 231}) {
                Setup s = Setup.defaults(id);
                var exact = render(s, lamp, 7, SAMPLES);
                for (int bands : new int[]{24, 64}) {
                    var quick = render(s, lamp, 7, bands);
                    check(quick.bands() == bands, "unexpected full sweep");
                    double norm = 0, error = 0;
                    for (int i = 0; i < exact.linear().length; i++) {
                        if (i % 4 == 3) continue;
                        double a = exact.linear()[i], b = quick.linear()[i];
                        norm += a * a;
                        error += (b - a) * (b - a);
                    }
                    check(norm > 0, "missing line signal");
                    worst = Math.max(worst, Math.sqrt(error / norm));
                }
            }
        }
        System.out.printf(Locale.ROOT, "Line lamps, 48 previews, worst relative RMS %.9g%n", worst);
        check(worst < .001, "lamp-weighted preview");
    }

    private static void rejected(Runnable request) {
        try { request.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid request accepted");
    }


    private static void stageEdits() {
        int cases = 0;
        for (String expression : new String[]{
                "albedo = vec3(.9,.3,.1)", "pigment = 30", "reflectance = .25", "roughness = .91",
                "grain = vec3(.8,1,0)", "sheen = .9", "normal = vec3(.3,0,1)", "f0 = .33",
                "tag = 41\nroughness = value + tag/200", "anisotropy = vec3(.76,.2,0)",
                "conductor = vec3(2,3,.7)", "film = vec3(135,1.46,.82)", "bsdf = .4",
                "spectrum = step(500,lambda)", "illuminant = blackbody(2500)", "index = vec3(1.52,1.5,1.31)"}) {
            int id = expression.startsWith("anisotropy") || expression.startsWith("conductor") ||
                    expression.startsWith("film") ? 230 : 8;
            var setup = Setup.defaults(id);
            if (expression.startsWith("index"))
                setup = new Setup(id, setup.tint(), 55, 100, 0, 0, 0, 0, false, 0);
            var program = Program.compile("spectralgi 1\n" + expression + "\n");
            var edited = render(setup, program, 9, 24);
            var bare = render(setup, Program.compile(LabTake.EMPTY), 9, edited.bands());
            double peak = 0;
            for (int i = 0; i < bare.linear().length; i++)
                peak = Math.max(peak, Math.abs(edited.linear()[i] - bare.linear()[i]));
            check(program.unused(setup).isEmpty() && peak > .0001, "no effect from " + expression);
            cases++;
        }
        System.out.println("PASS " + cases + " material and lamp stage edits");
    }

    private static void inputs() {
        var setup = Setup.defaults(0);
        float[] weights = new float[3 * SAMPLES];
        for (float[] words : new float[][]{new float[1], {73911, 1, 0, 0}, {1, 2, Float.NaN, 0},
                                          {73911, 1, 1, 1, 4, 1, 0, 0, 22, 0, 0, 0}})
            rejected(() -> evaluate(setup.input(), words, weights, 2, 1, -1, -1));
        var p = Program.compile("spectralgi 1\nsky = value\npost = value\n");
        check("sky, post".equals(p.unused(setup)), "stage coverage");
        rejected(() -> render(setup, p, 0, 12));
        rejected(() -> render(setup, p, 1, SAMPLES + 1));
        rejected(() -> render(setup, p, 513, 1));
        rejected(() -> evaluate(setup.input(), p.words(), weights, 2, 1, 1, 1));
        rejected(() -> evaluate(setup.input(), p.words(), weights, 16, SAMPLES, 0, 0));
        float[] corrupt = setup.input();
        corrupt[0] = 229;
        rejected(() -> evaluate(corrupt, p.words(), weights, 16, SAMPLES, -1, -1));
        var disabled = render(setup, p, 16, 19);
        var clean = render(setup, Program.compile(LabTake.EMPTY), 16, 19);
        check(Arrays.equals(disabled.linear(), clean.linear()), "unused stages");
        System.out.println("PASS 10 malformed requests, unimplemented stages and recovery");
    }

    public static void main(String[] args) throws IOException {
        System.load(Path.of(args[0]).toAbsolutePath().toString());
        inputs();
        metal(Path.of(args[1]));
        waterLayer();
        reciprocity();
        integrate();
        bandSelection();
        stageEdits();
        System.out.println("PASS material optics");
    }
}
