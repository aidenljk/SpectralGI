package dev.spectralgi.material;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.GraphicsProgram.Stage;
import dev.spectralgi.api.Pigment;
import dev.spectralgi.api.StandardObserver;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.stream.Collectors;

/** Orthographic, direct lighting only. Values stay signed and linear until display. */
final class LabPreview {
    static final int FIRST = 360, SAMPLES = 471;
    static final String[] METALS = {"Fe", "Au", "Al", "Cr", "Cu", "Pb", "Pt", "Ag"};
    private static final float[] OBSERVER = observer();
    private static final EnumSet<Stage> SUPPORTED = EnumSet.of(
            Stage.ALBEDO, Stage.PIGMENT, Stage.REFLECTANCE, Stage.ROUGHNESS, Stage.GRAIN, Stage.SHEEN,
            Stage.NORMAL, Stage.F0, Stage.TAG, Stage.ANISOTROPY, Stage.CONDUCTOR, Stage.FILM,
            Stage.BSDF, Stage.SPECTRUM, Stage.ILLUMINANT, Stage.INDEX);

    static native void cancel();
    static native float[] evaluate(float[] settings, float[] pack, float[] sensor, int size, int bands, int x, int y);

    private static float[] observer() {
        float[] curve = new float[3 * SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            var rgb = StandardObserver.rgb(FIRST + i);
            curve[3 * i] = (float) rgb.r();
            curve[3 * i + 1] = (float) rgb.g();
            curve[3 * i + 2] = (float) rgb.b();
        }
        return curve;
    }

    enum Quality {
        DRAFT(144, 24), STUDIO(320, 64), FULL(320, SAMPLES);
        final int size, bands;
        Quality(int size, int bands) { this.size = size; this.bands = bands; }
        @Override public String toString() { return size + " px  /  " + bands + (bands == SAMPLES ? " λ" : "+ λ"); }
    }

    record Tint(float r, float g, float b) {
        Tint {
            if (!valid(r) || !valid(g) || !valid(b)) throw new IllegalArgumentException("Invalid linear tint");
        }
        private static boolean valid(float f) { return f >= 0 && f <= 1; }
        private static float channel(double f) { return (float) Math.clamp(f, 0., 1.); }
        static Tint reference(int id) {
            if (id >= 230) return new Tint(1, 1, 1);
            if (id == 0) return new Tint(.55f, .55f, .55f);
            var p = Pigment.fromCode(id).referenceRgb();
            return new Tint(channel(p.r()), channel(p.g()), channel(p.b()));
        }
        static Tint from(Color c) {
            return new Tint(linear(c.getRed()), linear(c.getGreen()), linear(c.getBlue()));
        }
        private static float linear(int component) {
            double t = component / 255.;
            return (float) (t <= .04045 ? t / 12.92 : Math.pow((t + .055) / 1.055, 2.4));
        }
        Color chip() { return new Color(srgb(r), srgb(g), srgb(b)); }
    }

    record Setup(int id, Tint tint, int rough, int water, int pile, int grain,
                 int azimuth, int altitude, boolean plane, int fill) {
        Setup {
            if (!(id >= 0 && id <= 31 || id >= 230 && id <= 237) || rough < 5 || rough > 100 ||
                    water < 0 || water > 100 || pile < 0 || pile > 100 || grain < 0 || grain > 100 ||
                    pile * grain > 0 || id >= 230 && pile + grain != 0 || fill < 0 || fill > 100 ||
                    azimuth < -180 || azimuth > 180 || altitude < -85 || altitude > 85)
                throw new IllegalArgumentException("Invalid studio setup");
        }
        static Setup defaults(int id) {
            return new Setup(id, Tint.reference(id), id >= 230 ? 43 : 62, 0, 0, 0, -43, 34, false, 44);
        }
        float[] input() {
            return new float[] {id, tint.r, tint.g, tint.b, rough / 100f, water / 100f, pile / 100f,
                    grain / 100f, azimuth, altitude, plane ? 1 : 0, fill / 100f};
        }
    }

    record Program(String text, GraphicsProgram code) {
        static Program compile(String source) {
            if (source.getBytes(StandardCharsets.UTF_8).length > GraphicsProgram.MAX_SOURCE)
                throw new IllegalArgumentException("Graphics pack exceeds 64 KiB");
            return new Program(source, GraphicsProgram.compile(source));
        }
        float[] words() {
            float[] camera = code.apply(new float[Environment.FLOATS]);
            return Arrays.copyOfRange(camera, Environment.FLOATS, camera.length);
        }
        // A closed-form pack may put an arbitrarily narrow notch or line
        // between quadrature nodes. Promote both sides of such comparisons.
        int bands(Setup s, int requested) {
            var stages = code.stages();
            boolean spectral = stages.contains(Stage.SPECTRUM) ||
                    (s.water() > 0 && stages.contains(Stage.INDEX)) ||
                    (s.id() >= 230 ? stages.contains(Stage.FILM) || stages.contains(Stage.CONDUCTOR)
                            : stages.contains(Stage.REFLECTANCE));
            return spectral ? SAMPLES : requested;
        }
        String unused(Setup s) {
            EnumSet<Stage> allowed = EnumSet.copyOf(SUPPORTED);
            if (s.water() == 0) allowed.remove(Stage.INDEX);
            if (s.id() >= 230) {
                allowed.removeAll(EnumSet.of(Stage.ALBEDO, Stage.F0, Stage.REFLECTANCE, Stage.PIGMENT, Stage.SHEEN, Stage.GRAIN));
            } else allowed.removeAll(EnumSet.of(Stage.ANISOTROPY, Stage.CONDUCTOR, Stage.FILM));
            return code.stages().stream().filter(stage -> !allowed.contains(stage)).sorted()
                    .map(Stage::id).collect(Collectors.joining(", "));
        }
    }

    record Probe(int x, int y, float[] samples) {
        float channel(int c, int i) { return samples[4 + 3 * i + c]; }
        String rgb() {
            return String.format(Locale.ROOT, "%.4f   %.4f   %.4f", samples[0], samples[1], samples[2]);
        }
    }

    record Frame(Setup setup, Program program, int size, int bands, float[] linear) {
        boolean valid(int x, int y) {
            return x >= 0 && x < size && y >= 0 && y < size && linear[4 * (y * size + x) + 3] != 0;
        }
        Probe probe(int x, int y) {
            if (!valid(x, y)) throw new IllegalArgumentException("Outside the sample");
            return new Probe(x, y, evaluate(setup.input(), program.words(), OBSERVER, size, SAMPLES, x, y));
        }
        BufferedImage display(int tenths) {
            var image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
            double gain = Math.pow(2., tenths / 10.);
            for (int i = 0; i < linear.length; i += 4) {
                if (linear[i + 3] == 0) continue;
                int rgb = tone(linear[i] * gain) << 16 | tone(linear[i + 1] * gain) << 8 | tone(linear[i + 2] * gain);
                image.setRGB(i / 4 % size, i / 4 / size, Math.round(255 * linear[i + 3]) << 24 | rgb);
            }
            return image;
        }
    }

    static Frame render(Setup setup, Program program, int size, int bands) {
        if (bands < 1 || bands > SAMPLES) throw new IllegalArgumentException("Invalid band count");
        bands = program.bands(setup, bands);
        return new Frame(setup, program, size, bands, evaluate(setup.input(), program.words(), OBSERVER, size, bands, -1, -1));
    }

    private static int tone(double v) {
        return v <= 0 ? 0 : srgb(Math.min(1., v * (1. + v / 16.) / (1. + v)));
    }
    private static int srgb(double v) {
        return (int) Math.round(255. * (v < .0031308 ? v * 12.92 : 1.055 * Math.pow(v, 1. / 2.4) - .055));
    }

    private LabPreview() {}
}
