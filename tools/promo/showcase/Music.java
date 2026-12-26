import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The promo's soundtrack, synthesised from scratch (no samples, no third-party music): 120 BPM in D minor, one bar = 2 s
 * = 48 video frames, so every cut of Promo.java sits on a beat. Sections (bar b covers [2b, 2b + 2) s):
 * <pre>
 *  b0-3   intro      pad swell, shimmer, riser into the cathedral (8 s)
 *  b4-6   A          half-time kick, pluck arpeggio, pulsing bass
 *  b7-8   underwater the whole mix behind a low-pass (sakura under water), opening at the surface (18 s)
 *  b9-10  A'         full band, hats
 *  b11-14 night      bell melody over the harbour, beat back in b13
 *  b15-17 build      four-on-the-floor, snare roll, riser
 *  b18-22 climax     the grotto: full beat, rolling bass, lead melody
 *  b23-24 breakdown  particles fly: drums out, swirl and riser
 *  b25-29 logo       impact at 50 s, D major (the minor key resolves to major when the logo locks), fade
 * </pre>
 * java Music.java out.wav
 */
public class Music {
    static final int SR = 48000;
    static final double STEP = 0.125;   // a sixteenth at 120 BPM
    static final double LEN = 61.0;
    static final int N = (int) (LEN * SR);
    static final Random RND = new Random(11);

    // ---------------------------------------------------------------- harmony
    static final String[] CHORD = {
        "Dm", "Dm", "Bb", "C",          // intro
        "Dm", "Bb", "F", "C",           // A
        "Dm", "Bb", "C",                // underwater -> surface
        "Bb", "F", "Gm", "C",           // night
        "Dm", "Bb", "A",                // build
        "Dm", "Bb", "F", "C", "Bb",     // climax
        "Gm", "Asus",                   // breakdown
        "D", "G", "D", "D", "D", "D"};  // logo
    static int[] pad(String c) {
        return switch (c) {
            case "Dm" -> new int[]{50, 57, 62, 65, 69};
            case "Bb" -> new int[]{46, 53, 58, 62, 65};
            case "F" -> new int[]{53, 57, 60, 65, 69};
            case "C" -> new int[]{48, 55, 60, 64, 67};
            case "Gm" -> new int[]{43, 50, 55, 58, 62};
            case "A" -> new int[]{45, 52, 57, 61, 64};
            case "Asus" -> new int[]{45, 52, 57, 62, 64};
            case "D" -> new int[]{50, 57, 62, 66, 69, 76};
            case "G" -> new int[]{43, 50, 55, 59, 62, 69};
            default -> throw new IllegalArgumentException(c);
        };
    }
    static int root(String c) {
        return switch (c) {
            case "Dm", "D" -> 38; case "Bb" -> 34; case "F" -> 41; case "C" -> 36; case "Gm", "G" -> 31;
            case "A", "Asus" -> 33; default -> throw new IllegalArgumentException(c);
        };
    }
    /** chord tones for the arpeggio, two octaves from the 4th */
    static int[] arp(String c) {
        int[] p = pad(c);
        int[] t = {p[2], p[3], p[4], p[2] + 12, p[3] + 12, p[4] + 12};
        return t;
    }
    static double hz(double midi) { return 440 * Math.pow(2, (midi - 69) / 12); }
    static String chordAt(double t) { return CHORD[Math.min(CHORD.length - 1, (int) (t / 2))]; }

    // ---------------------------------------------------------------- buses
    static final class Bus {
        final float[] l = new float[N], r = new float[N];
        final double rev, dly; final boolean duck;
        Bus(double rev, double dly, boolean duck) { this.rev = rev; this.dly = dly; this.duck = duck; }
        void add(int i, double s, double pan) {
            if (i < 0 || i >= N) return;
            double a = (pan + 1) * Math.PI / 4;
            l[i] += (float) (s * Math.cos(a)); r[i] += (float) (s * Math.sin(a));
        }
        void add2(int i, double sl, double sr) {
            if (i < 0 || i >= N) return;
            l[i] += (float) sl; r[i] += (float) sr;
        }
    }
    static final Bus PAD = new Bus(.35, 0, true), BASS = new Bus(0, 0, true), ARP = new Bus(.3, .35, true),
        LEAD = new Bus(.35, .3, true), BELL = new Bus(.55, .35, false), DRUM = new Bus(.08, 0, false),
        PERC = new Bus(.25, 0, false), FX = new Bus(.45, 0, false), HIT = new Bus(.6, 0, false);
    static final Bus[] BUSES = {PAD, BASS, ARP, LEAD, BELL, DRUM, PERC, FX, HIT};
    static final List<Double> KICKS = new ArrayList<>();

    static int idx(double t) { return (int) Math.round(t * SR); }

    // ---------------------------------------------------------------- DSP pieces
    static double blep(double t, double dt) {
        if (t < dt) { t /= dt; return t + t - t * t - 1; }
        if (t > 1 - dt) { t = (t - 1) / dt; return t * t + t + t + 1; }
        return 0;
    }
    static final class Saw {
        double ph, inc;
        Saw(double hz, double phase) { inc = hz / SR; ph = phase; }
        double next() {
            double t = ph; ph += inc; if (ph >= 1) ph -= 1;
            return 2 * t - 1 - blep(t, inc);
        }
    }
    /** topology-preserving state-variable filter (Zavalishin) */
    static final class Svf {
        double ic1, ic2, a1, a2, a3, k, lp, bp, hp;
        Svf set(double hz, double q) {
            double g = Math.tan(Math.PI * Math.min(Math.max(hz, 10), SR * .45) / SR);
            k = 1 / q; a1 = 1 / (1 + g * (g + k)); a2 = g * a1; a3 = g * a2; return this;
        }
        double run(double x) {
            double v3 = x - ic2, v1 = a1 * ic1 + a2 * v3, v2 = ic2 + a2 * ic1 + a3 * v3;
            ic1 = 2 * v1 - ic1; ic2 = 2 * v2 - ic2; lp = v2; bp = v1; hp = x - k * v1 - v2; return lp;
        }
    }
    static double adsr(double t, double dur, double a, double d, double s, double r) {
        if (t < 0) return 0;
        double held = Math.min(t, dur), v;
        if (held < a) v = held / a; else if (held < a + d) v = 1 - (1 - s) * (held - a) / d; else v = s;
        if (t <= dur) return v;
        double x = (t - dur) / r;
        return x >= 1 ? 0 : v * (1 - x) * (1 - x);
    }
    static double noise() { return RND.nextDouble() * 2 - 1; }
    static double smooth(double e0, double e1, double x) {
        double t = Math.min(1, Math.max(0, (x - e0) / (e1 - e0))); return t * t * (3 - 2 * t);
    }

    // ---------------------------------------------------------------- instruments
    /** supersaw chord, one filter pair for the whole chord (the cutoff is shared) */
    static void padChord(double t0, double dur, int[] notes, double gain, double attack, double release) {
        int voices = 7;
        double[] det = {-17, -11, -5, 0, 5, 11, 17}, pans = {-.9, .6, -.4, 0, .4, -.6, .9};
        List<Saw> saws = new ArrayList<>();
        List<Double> pan = new ArrayList<>();
        for (int n : notes)
            for (int v = 0; v < voices; v++) {
                saws.add(new Saw(hz(n + det[v] / 100), RND.nextDouble()));
                pan.add(pans[v]);
            }
        Svf fl = new Svf(), fr = new Svf(), hl = new Svf(), hr = new Svf();
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + dur + release));
        double norm = gain / Math.sqrt(saws.size());
        for (int i = i0; i < i1; i++) {
            double t = (double) i / SR;
            if ((i - i0) % 32 == 0) {
                double c = padCutoff(t); fl.set(c, .75); fr.set(c, .75); hl.set(120, .7); hr.set(120, .7);
            }
            double sl = 0, sr = 0;
            for (int s = 0; s < saws.size(); s++) {
                double x = saws.get(s).next(), p = pan.get(s);
                sl += x * (1 - p) * .5; sr += x * (1 + p) * .5;
            }
            double e = adsr(t - t0, dur, attack, .5, .85, release) * norm;
            fl.run(sl); fr.run(sr); hl.run(fl.lp); hr.run(fr.lp);
            PAD.add2(i, (fl.lp - hl.lp) * e, (fr.lp - hr.lp) * e);
        }
    }
    static double padCutoff(double t) {
        if (t < 8) return 300 + 1500 * smooth(0, 8, t);
        if (t < 22) return 2200;
        if (t < 30) return 1300;
        if (t < 36) return 1300 + 3000 * smooth(30, 36, t);
        if (t < 46) return 4500;
        if (t < 50) return 1500 + 4500 * smooth(46, 50, t);
        return 3500 - 1800 * smooth(50, 60, t);
    }
    static void bassNote(double t0, double dur, int midi, double gain, double cutoff) {
        Saw a = new Saw(hz(midi), 0), b = new Saw(hz(midi) * 1.004, .3);
        Svf f = new Svf();
        double w = 2 * Math.PI * hz(midi) / SR, ph = 0;
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + dur + .08));
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            if ((i - i0) % 16 == 0) f.set(cutoff * (1 + 2.5 * Math.exp(-t / .05)), .9);
            double e = adsr(t, dur, .004, .1, .8, .06);
            double sub = Math.sin(ph); ph += w;
            double v = .55 * sub + .45 * f.run(.5 * (a.next() + b.next()));
            BASS.add(i, Math.tanh(1.4 * v) * e * gain, 0);
        }
    }
    static void pluck(double t0, int midi, double gain, double bright, double pan) {
        Saw a = new Saw(hz(midi), RND.nextDouble()), b = new Saw(hz(midi), 0), c = new Saw(hz(midi) * 1.006, .5);
        b.ph = (a.ph + .5) % 1;
        Svf f = new Svf();
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + .5));
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            if ((i - i0) % 16 == 0) f.set(300 + bright * Math.exp(-t / .09), 1.2);
            double sa = a.next(), sb = b.next(), sc = c.next();
            double x = .35 * (sa + sc) + .3 * (sa - sb);  // two detuned saws plus a square (saw minus half-phase saw)
            double e = Math.min(1, t / .002) * Math.exp(-t / .16);
            ARP.add(i, f.run(x) * e * gain, pan);
        }
    }
    /** FM bell: glassy, inharmonic (ratio 3.5) */
    static void bell(Bus bus, double t0, double midi, double gain, double decay, double pan) {
        double f = hz(midi), wc = 2 * Math.PI * f / SR, wm = 2 * Math.PI * f * 3.5 / SR, w2 = 2 * Math.PI * f * 2.0 / SR;
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + decay * 5));
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR, n = i - i0;
            double index = 2.2 * Math.exp(-t / .25);
            double v = Math.sin(wc * n + index * Math.sin(wm * n)) + .25 * Math.sin(w2 * n) * Math.exp(-t / (decay * .4));
            double e = Math.min(1, t / .002) * Math.exp(-t / decay);
            bus.add(i, v * e * gain, pan);
        }
    }
    static void lead(double t0, double dur, int midi, double gain) {
        double[] det = {-12, -6, 0, 6, 12}, pans = {-.5, .25, 0, -.25, .5};
        Saw[] s = new Saw[5];
        for (int v = 0; v < 5; v++) s[v] = new Saw(hz(midi + det[v] / 100), RND.nextDouble());
        double[] inc = new double[5];
        for (int v = 0; v < 5; v++) inc[v] = s[v].inc;
        Svf fl = new Svf(), fr = new Svf();
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + dur + .25));
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            double vib = Math.pow(2, .0015 * smooth(.15, .4, t) * Math.sin(2 * Math.PI * 5.2 * t));
            if ((i - i0) % 32 == 0) { double c = 1200 + 2600 * Math.exp(-t / .3); fl.set(c, .8); fr.set(c, .8); }
            double sl = 0, sr = 0;
            for (int v = 0; v < 5; v++) {
                s[v].inc = inc[v] * vib; double x = s[v].next();
                sl += x * (1 - pans[v]); sr += x * (1 + pans[v]);
            }
            double e = adsr(t, dur, .012, .2, .75, .25) * gain / 5;
            LEAD.add2(i, fl.run(sl) * e, fr.run(sr) * e);
        }
        bell(LEAD, t0, midi + 12, gain * .18, .5, 0);
    }
    static void kick(double t0, double gain) {
        KICKS.add(t0);
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + .6));
        double ph = 0;
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            double f = 44 + 120 * Math.exp(-t / .03) + 40 * Math.exp(-t / .006);
            ph += 2 * Math.PI * f / SR;
            double e = Math.min(1, t / .001) * Math.exp(-t / .3);
            double v = Math.tanh(1.8 * Math.sin(ph) * e) + noise() * .25 * Math.exp(-t / .003);
            DRUM.add(i, v * gain, 0);
        }
    }
    static void clap(double t0, double gain) {
        Svf bl = new Svf().set(1300, 1.1), br = new Svf().set(1500, 1.1);
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + .5));
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            double e = 0;
            for (double o : new double[]{0, .011, .022}) if (t >= o) e = Math.max(e, Math.exp(-(t - o) / .007));
            if (t >= .03) e = Math.max(e, .55 * Math.exp(-(t - .03) / .11));
            bl.run(noise()); br.run(noise());
            PERC.add2(i, bl.bp * e * gain * 2.2, br.bp * e * gain * 2.2);
        }
    }
    static void snare(double t0, double gain) {
        Svf h = new Svf().set(1800, .7);
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + .3));
        double ph = 0;
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            ph += 2 * Math.PI * (185 + 60 * Math.exp(-t / .01)) / SR;
            double v = .5 * Math.sin(ph) * Math.exp(-t / .06);
            h.run(noise());
            v += .7 * h.hp * Math.exp(-t / .1);
            PERC.add(i, v * gain, 0);
        }
    }
    static void hat(double t0, double gain, double decay, double pan) {
        Svf h = new Svf().set(7500, .8), h2 = new Svf().set(7500, .8);
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + decay * 6));
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            h.run(noise()); h2.run(h.hp);
            PERC.add(i, h2.hp * Math.exp(-t / decay) * gain, pan);
        }
    }
    static float[][] crashBuf(double len, double gain) {
        int n = (int) (len * SR);
        float[][] b = new float[2][n];
        double[] fr = {205.3, 304.4, 369.6, 522.7, 540.0, 800.0};
        for (int c = 0; c < 2; c++) {
            Svf h = new Svf().set(5000, .7), h2 = new Svf().set(3000, .7);
            double[] ph = new double[6];
            for (int i = 0; i < n; i++) {
                double t = (double) i / SR, m = 0;
                for (int k = 0; k < 6; k++) { ph[k] += fr[k] * 1.7 / SR; m += (ph[k] % 1) < .5 ? 1 : -1; }
                h.run(noise() + .15 * m); h2.run(h.hp);
                double e = Math.min(1, t / .002) * (.6 * Math.exp(-t / .25) + .4 * Math.exp(-t / (len * .35)));
                b[c][i] = (float) (h2.hp * e * gain);
            }
        }
        return b;
    }
    static void crash(double t0, double gain) {
        float[][] b = crashBuf(3.5, gain);
        int i0 = idx(t0);
        for (int i = 0; i < b[0].length; i++) PERC.add2(i0 + i, b[0][i], b[1][i]);
    }
    /** reversed cymbal swelling into tEnd */
    static void reverseCymbal(double tEnd, double len, double gain) {
        float[][] b = crashBuf(len, gain);
        int i1 = idx(tEnd), n = b[0].length;
        for (int i = 0; i < n; i++) {
            double fade = Math.pow((double) (n - i) / n, .5);
            FX.add2(i1 - 1 - i, b[0][i] * fade, b[1][i] * fade);
        }
    }
    static void impact(double t0, double size, double gain) {
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + 4 * size));
        Svf lp = new Svf().set(900, .7), lp2 = new Svf().set(700, .7);
        double ph = 0;
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            ph += 2 * Math.PI * (30 + 50 * Math.exp(-t / (.25 * size))) / SR;
            double boom = Math.sin(ph) * Math.exp(-t / (.9 * size));
            lp.run(noise()); lp2.run(noise());
            double nz = Math.exp(-t / (.12 * size));
            HIT.add2(i, (Math.tanh(1.5 * boom) + lp.lp * 1.6 * nz) * gain, (Math.tanh(1.5 * boom) + lp2.lp * 1.6 * nz) * gain);
        }
    }
    /** filtered-noise riser plus a rising saw, t0..t1 */
    static void riser(double t0, double t1, double gain, double fromHz, double toHz) {
        Svf bl = new Svf(), br = new Svf(), sf = new Svf();
        Saw s1 = new Saw(hz(50), 0), s2 = new Saw(hz(50), .5);
        int i0 = idx(t0), i1 = Math.min(N, idx(t1));
        double base1 = s1.inc, base2 = s2.inc;
        for (int i = i0; i < i1; i++) {
            double u = (double) (i - i0) / (i1 - i0);
            if ((i - i0) % 32 == 0) {
                double c = fromHz * Math.pow(toHz / fromHz, u); bl.set(c, 2.2); br.set(c * 1.07, 2.2); sf.set(c * .7, 1);
            }
            double p = Math.pow(2, 2 * u);
            s1.inc = base1 * p; s2.inc = base2 * p * 1.01;
            double e = u * u * gain;
            bl.run(noise()); br.run(noise());
            double saw = sf.run(.5 * (s1.next() + s2.next())) * .35;
            FX.add2(i, (bl.bp * 1.5 + saw) * e, (br.bp * 1.5 + saw) * e);
        }
    }
    static void whoosh(double t0, double dur, double panFrom, double panTo, double fromHz, double toHz, double gain) {
        Svf b = new Svf();
        int i0 = idx(t0), i1 = Math.min(N, idx(t0 + dur));
        for (int i = i0; i < i1; i++) {
            double u = (double) (i - i0) / (i1 - i0);
            if ((i - i0) % 32 == 0) b.set(fromHz * Math.pow(toHz / fromHz, u), 1.6);
            double e = Math.pow(Math.sin(Math.PI * Math.pow(u, .7)), 2) * gain;
            b.run(noise());
            FX.add(i, b.bp * 2 * e, panFrom + (panTo - panFrom) * u);
        }
    }
    /** water surfacing: a low noise burst and quick bubbles */
    static void splash(double t0, double gain) {
        Svf lp = new Svf().set(2500, .7), lp2 = new Svf().set(2200, .7);
        int i0 = idx(t0 - .05), i1 = Math.min(N, idx(t0 + 1.2));
        for (int i = i0; i < i1; i++) {
            double t = (double) (i - i0) / SR;
            double e = Math.min(1, t / .04) * Math.exp(-t / .3) * gain;
            lp.run(noise()); lp2.run(noise());
            FX.add2(i, lp.lp * e, lp2.lp * e);
        }
        for (int k = 0; k < 14; k++) {
            double ts = t0 - .6 + RND.nextDouble() * .7, f0 = 300 + RND.nextDouble() * 500, pan = noise() * .8;
            int a = idx(ts), b = Math.min(N, idx(ts + .05));
            double ph = 0;
            for (int i = a; i < b; i++) {
                double t = (double) (i - a) / SR;
                ph += 2 * Math.PI * f0 * (1 + 6 * t / .05) / SR;
                FX.add(i, Math.sin(ph) * Math.sin(Math.PI * t / .05) * gain * .25, pan);
            }
        }
    }
    /** sparkle dust: many tiny high bells, density from d0 to d1 per second */
    static void dust(double t0, double t1, double d0, double d1, double gain) {
        int[] scale = {74, 77, 81, 84, 86, 89, 93, 96, 98};
        double t = t0;
        while (t < t1) {
            double u = (t - t0) / (t1 - t0), d = d0 + (d1 - d0) * u;
            bell(BELL, t, scale[RND.nextInt(scale.length)], gain * (.5 + .5 * RND.nextDouble()), .35 + .3 * RND.nextDouble(),
                 noise() * .9);
            t += -Math.log(1 - RND.nextDouble()) / d;
        }
    }
    /** circling noise for the particle vortex: band and pan LFO speed up */
    static void swirl(double t0, double t1, double gain) {
        Svf b = new Svf(), b2 = new Svf();
        int i0 = idx(t0), i1 = Math.min(N, idx(t1));
        double ph = 0;
        for (int i = i0; i < i1; i++) {
            double u = (double) (i - i0) / (i1 - i0);
            if ((i - i0) % 32 == 0) { b.set(500 * Math.pow(8, u), 3); b2.set(700 * Math.pow(8, u), 3); }
            ph += 2 * Math.PI * (.5 + 5.5 * u * u) / SR;
            double e = smooth(0, .15, u) * (.4 + .6 * u) * gain;
            b.run(noise()); b2.run(noise());
            double pan = Math.sin(ph);
            FX.add(i, b.bp * 2.5 * e, pan * .9);
            FX.add(i, b2.bp * 1.5 * e, -pan * .6);
        }
    }
    /** glassy upward sweep ("shing") for the logo glint */
    static void shing(double t0, double gain) {
        int[] notes = {74, 78, 81, 86, 90, 93, 98, 102};
        for (int k = 0; k < notes.length; k++) bell(BELL, t0 + k * .035, notes[k], gain * (1 - k * .06), .9, -.6 + 1.2 * k / notes.length);
    }

    // ---------------------------------------------------------------- arrangement
    static void arrange() {
        // pads: a chord per bar
        for (int b = 0; b < CHORD.length; b++) {
            double t = b * 2.0, g = .16;
            if (b < 4) g = .12 + .06 * b / 4.0;
            if (b >= 11 && b <= 14) g = .15;
            if (b >= 18 && b <= 22) g = .17;
            if (b >= 25) g = .2;
            double att = b == 0 ? 2.5 : (b >= 25 ? .05 : .35);
            double dur = 2.0;
            if (b == 24) dur = 1.75;               // a breath before the logo hit
            if (b >= 25) dur = 2.0;
            if (b >= 29) dur = 1.0;
            int[] notes = pad(CHORD[b]);
            if (b == 24) { padChord(t, 1.0, pad("Asus"), g, att, .4); padChord(t + 1.0, .75, pad("A"), g, .2, .25); continue; }
            padChord(t, dur, notes, g, att, b >= 25 ? 2.5 : 1.0);
        }
        // sub drone in the intro and the outro
        for (int b : new int[]{0, 1, 2, 3}) bassNote(b * 2.0, 2.0, root(CHORD[b]), b == 0 ? .12 : .2, 120);
        for (int b = 25; b < 30; b++) bassNote(b * 2.0, b == 29 ? 1.5 : 2.0, root(CHORD[b]), .22 * (b == 25 ? 1 : .8), 140);

        // intro: shimmer while the light line draws, a riser into the cathedral reveal
        dust(.4, 8, 2, 7, .035);
        for (int k = 0; k < 4; k++) bell(BELL, .5 + k * .09, new int[]{62, 69, 74, 81}[k], .06, 1.8, -.4 + .27 * k);
        riser(4.5, 8.0, .14, 250, 7000);
        reverseCymbal(8.0, 2.0, .35);
        impact(8.0, 1.0, .45);
        crash(8.0, .3);

        // drums and band, bar by bar
        for (int b = 4; b < 25; b++) {
            double t = b * 2.0;
            String c = CHORD[b];
            boolean A = b >= 4 && b <= 10, night = b >= 11 && b <= 14, build = b >= 15 && b <= 17, climax = b >= 18 && b <= 22;
            if (A || (night && b >= 13)) {
                kick(t, .62); kick(t + 10 * STEP, .55);
                if (b == 9 || b == 10) kick(t + 6 * STEP, .45);
                clap(t + 8 * STEP, night ? .18 : .25);
            }
            if (b == 9 || b == 10)
                for (int s = 0; s < 16; s++) hat(t + s * STEP, s % 4 == 2 ? .13 : .05, s % 4 == 2 ? .05 : .02, .3);
            if (night && b >= 13)
                for (int s = 0; s < 16; s++) hat(t + s * STEP, s % 2 == 1 ? .045 : .02, .03, -.3);
            if (build) {
                int steps = b == 17 ? 12 : 16;
                for (int s = 0; s < steps; s += 4) kick(t + s * STEP, .6);
                if (b >= 16) { clap(t + 4 * STEP, .22); if (b == 16) clap(t + 12 * STEP, .22); }
                for (int s = 0; s < 16; s++) hat(t + s * STEP, s % 2 == 1 ? .08 : .03, .03, .25);
            }
            if (climax) {
                for (int s = 0; s < 16; s += 4) kick(t + s * STEP, .66);
                clap(t + 4 * STEP, .3); clap(t + 12 * STEP, .3);
                for (int s = 2; s < 16; s += 4) hat(t + s * STEP, .1, .14, .35);
                for (int s = 0; s < 16; s++) if (s % 4 != 2) hat(t + s * STEP, s % 2 == 1 ? .06 : .03, .02, -.35);
            }
            // bass
            int r = root(c);
            if (A) for (int s = 0; s < 16; s += 2) bassNote(t + s * STEP, STEP * 1.6, r + (s == 6 || s == 14 ? 12 : 0), .26, 380 + 200 * (b - 4) / 6.0);
            if (night && b < 13) bassNote(t, 2.0, r, .24, 200);
            if (night && b >= 13) for (int s = 0; s < 16; s += 2) bassNote(t + s * STEP, STEP * 1.6, r, .24, 300);
            if (build) for (int s = 0; s < 16; s += (b == 17 ? 1 : 2)) bassNote(t + s * STEP, STEP * (b == 17 ? .8 : 1.6), r, .24, 400 + 300 * (b - 15) / 2.0);
            if (climax) for (int s = 0; s < 16; s++) if (s % 4 != 0)
                bassNote(t + s * STEP, STEP * .85, r + (s % 4 == 3 ? 12 : 0), .27, 700);
            if (climax) for (int s = 0; s < 16; s += 4) bassNote(t + s * STEP, STEP * .9, r, .15, 200);
            // arpeggio
            int[] tones = arp(c);
            int[] pattern = {0, 1, 2, 4, 3, 2, 1, 2, 0, 1, 2, 5, 4, 2, 3, 1};
            if (A && b <= 6) for (int s = 0; s < 16; s += 2) pluck(t + s * STEP, tones[pattern[s]], .2, 1500 + 600 * (b - 4), s % 4 == 0 ? -.3 : .3);
            if (b == 7 || b == 8 || b == 9 || b == 10)
                for (int s = 0; s < 16; s++) pluck(t + s * STEP, tones[pattern[s]], b >= 9 ? .17 : .2, b >= 9 ? 3500 : 2200, s % 2 == 0 ? -.35 : .35);
            if (night && b >= 13) for (int s = 0; s < 16; s += 2) pluck(t + s * STEP, tones[pattern[s]], .12, 1400, s % 4 == 0 ? -.4 : .4);
            if (build) for (int s = 0; s < 16; s++) pluck(t + s * STEP, tones[pattern[s]], .14, 1500 + 1500 * ((b - 15) * 16 + s) / 48.0, s % 2 == 0 ? -.35 : .35);
            if (climax) for (int s = 0; s < 16; s++) pluck(t + s * STEP, tones[pattern[s]], .13, 3200, s % 2 == 0 ? -.4 : .4);
        }
        // T1 (14 s): whoosh left to right with the spectral wipe, a small hit
        whoosh(13.0, 1.0, -.9, .9, 500, 4000, .14);
        impact(14.0, .5, .16);
        // underwater -> surface (18 s)
        riser(16.6, 18.0, .08, 400, 5000);
        splash(18.0, .35);
        crash(18.0, .22);
        // T2 (22 s): zoom flash
        reverseCymbal(22.0, 1.2, .22);   // the defocus dissolve 21.5 .. 22.5: a soft swell, no whoosh
        impact(22.0, .8, .22);
        crash(22.0, .28);
        // night bell melody (b11-b14)
        double[][] mel = {
            {22, 77, 1.5}, {22.75, 74, .5}, {23, 70, 2},
            {24, 72, 1.5}, {24.75, 69, .5}, {25, 65, 2},
            {26, 74, 1.5}, {26.75, 70, .5}, {27, 67, 2},
            {28, 76, 1}, {28.5, 72, 1}, {29, 67, 1}, {29.5, 72, 1}};
        for (double[] m : mel) { bell(BELL, m[0], m[1], .12, 1.4, .15); bell(BELL, m[0], m[1] + 12, .03, .8, -.3); }
        // T3 (30 s): luma dissolve, soft swell
        reverseCymbal(30.0, 1.6, .22);
        // build into the drop (36 s)
        riser(32.0, 36.0, .16, 200, 9000);
        for (int k = 0; k < 8; k++) snare(34.0 + k * .125, .1 + .03 * k);
        for (int k = 0; k < 15; k++) snare(35.0 + k * .0625, .2 + .02 * k);
        reverseCymbal(36.0, 1.5, .3);
        impact(36.0, 1.2, .5);
        crash(36.0, .35);
        // climax lead (b18-b22)
        double[][] lead = {
            {36, 69, .5}, {36.5, 74, .25}, {36.75, 76, .25}, {37, 77, .75}, {37.75, 76, .25},
            {38, 74, .5}, {38.5, 77, .5}, {39, 74, .25}, {39.25, 72, .25}, {39.5, 70, .5},
            {40, 72, .5}, {40.5, 77, .5}, {41, 81, .75}, {41.75, 79, .25},
            {42, 79, .75}, {42.75, 76, .25}, {43, 72, .5}, {43.5, 76, .5},
            {44, 77, .5}, {44.5, 79, .5}, {45, 81, 1.0}};
        for (double[] m : lead) lead(m[0], m[2] * 2 * .95, (int) m[1], .22);
        crash(44.0, .3);
        // breakdown: particles leave the frame (44.75 s) and swirl into the logo (50 s)
        dust(44.6, 46.4, 30, 8, .045);
        swirl(46.0, 49.8, .16);
        riser(46.0, 49.75, .2, 150, 10000);
        for (int k = 0; k < 16; k++) snare(48.0 + k * .0625 * 1.75, .05 + .02 * k);
        // logo hit (50 s)
        impact(50.0, 1.6, .62);
        crash(50.0, .38);
        kick(50.0, .7);
        for (int k = 0; k < 6; k++) bell(BELL, 50.0, pad("D")[k] + 12, .07, 3.5, -.5 + .2 * k);
        shing(50.55, .09);
        // outro shimmer: slow D major cascades
        int[] dmaj = {74, 78, 81, 86, 88, 93};
        for (int k = 0; k < 24; k++) bell(BELL, 51.5 + k * .25, dmaj[k % 6] + (k / 6 % 2) * 0, .05 * (1 - k / 30.0), 1.6, Math.sin(k) * .7);
        dust(52, 58, 3, 1, .02);
    }

    // ---------------------------------------------------------------- mixdown
    static final class Freeverb {
        static final int[] COMB = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617}, AP = {556, 441, 341, 225};
        final float[][] cb = new float[16][], ab = new float[8][];
        final int[] ci = new int[16], ai = new int[8];
        final double[] filt = new double[16];
        final double fb, damp;
        Freeverb(double room, double damp) {
            double s = SR / 44100.0;
            for (int k = 0; k < 8; k++) { cb[k] = new float[(int) (COMB[k] * s)]; cb[k + 8] = new float[(int) ((COMB[k] + 23) * s)]; }
            for (int k = 0; k < 4; k++) { ab[k] = new float[(int) (AP[k] * s)]; ab[k + 4] = new float[(int) ((AP[k] + 23) * s)]; }
            fb = room * .28 + .7; this.damp = damp;
        }
        double ch(double x, int o) {
            double out = 0;
            for (int k = o; k < o + 8; k++) {
                float[] b = cb[k]; double y = b[ci[k]];
                filt[k] = y * (1 - damp) + filt[k] * damp;
                b[ci[k]] = (float) (x + filt[k] * fb);
                if (++ci[k] >= b.length) ci[k] = 0;
                out += y;
            }
            for (int k = o / 2; k < o / 2 + 4; k++) {
                float[] b = ab[k]; double y = b[ai[k]];
                b[ai[k]] = (float) (out + y * .5);
                if (++ai[k] >= b.length) ai[k] = 0;
                out = y - out;
            }
            return out;
        }
    }

    public static void main(String[] a) throws IOException {
        arrange();
        if (Boolean.getBoolean("stats")) {
            String[] names = {"PAD", "BASS", "ARP", "LEAD", "BELL", "DRUM", "PERC", "FX", "HIT"};
            double[][] sec = {{0, 8}, {8, 14}, {14, 18}, {18, 22}, {22, 30}, {30, 36}, {36, 46}, {46, 50}, {50, 58}};
            for (int k = 0; k < BUSES.length; k++) {
                StringBuilder sb = new StringBuilder(String.format("%-5s", names[k]));
                for (double[] q : sec) {
                    double e = 0; int a0 = idx(q[0]), a1 = idx(q[1]);
                    for (int i = a0; i < a1; i++) e += BUSES[k].l[i] * BUSES[k].l[i] + BUSES[k].r[i] * BUSES[k].r[i];
                    sb.append(String.format(" %6.1f", 10 * Math.log10(e / (2 * (a1 - a0)) + 1e-12)));
                }
                System.out.println(sb);
            }
        }
        // sidechain from the kicks
        float[] duck = new float[N];
        java.util.Arrays.fill(duck, 1f);
        for (double tk : KICKS) {
            int i0 = idx(tk), n = (int) (.28 * SR);
            for (int i = 0; i < n && i0 + i < N; i++) {
                double x = (double) i / n, g = 1 - .55 * (1 - x) * (1 - x);
                if (i0 + i >= 0) duck[i0 + i] = (float) Math.min(duck[i0 + i], g);
            }
        }
        float[] ml = new float[N], mr = new float[N], rl = new float[N], rr = new float[N], dl = new float[N], dr = new float[N];
        for (Bus b : BUSES)
            for (int i = 0; i < N; i++) {
                double g = (b.duck ? duck[i] : 1) * (b == DRUM ? .7 : b == LEAD ? 1.3 : 1), l = b.l[i] * g, r = b.r[i] * g;
                ml[i] += l; mr[i] += r; rl[i] += l * b.rev; rr[i] += r * b.rev; dl[i] += l * b.dly; dr[i] += r * b.dly;
            }
        // ping-pong delay, a dotted eighth, damped
        int dn = (int) (.375 * SR);
        float[] bl = new float[dn], br = new float[dn];
        double lpL = 0, lpR = 0;
        for (int i = 0, p = 0; i < N; i++, p = (p + 1) % dn) {
            double yl = bl[p], yr = br[p];
            lpL += .45 * (yl - lpL); lpR += .45 * (yr - lpR);
            bl[p] = (float) (dl[i] + dr[i] * 0 + lpR * .42);
            br[p] = (float) (dr[i] + lpL * .42);
            ml[i] += yl * .55; mr[i] += yr * .55;
            rl[i] += yl * .2; rr[i] += yr * .2;
        }
        // reverb: pre-delay, low cut on the send, a large dark room
        Freeverb rv = new Freeverb(.9, .35);
        Svf hl = new Svf().set(250, .7), hr = new Svf().set(250, .7);
        int pre = (int) (.03 * SR);
        for (int i = 0; i < N; i++) {
            int j = i - pre;
            double xl = j >= 0 ? rl[j] : 0, xr = j >= 0 ? rr[j] : 0;
            hl.run(xl); hr.run(xr);
            double in = (hl.hp + hr.hp) * .015;
            double wl = rv.ch(in + hl.hp * .01, 0), wr = rv.ch(in + hr.hp * .01, 8);
            ml[i] += wl * 1.0; mr[i] += wr * 1.0;
        }
        // master: underwater low-pass (14-18 s), low cut, fade out
        Svf ul = new Svf(), ur = new Svf(), cl = new Svf().set(28, .7), cr = new Svf().set(28, .7);
        for (int i = 0; i < N; i++) {
            double t = (double) i / SR;
            double c = 20000;
            if (t > 13.95 && t < 18.0) c = 650 * Math.pow(1.9, smooth(16.8, 17.95, t) * 2) + 19000 * smooth(14.0, 13.95, t);
            if ((i & 31) == 0) { ul.set(c, .9); ur.set(c, .9); }
            double l = ml[i], r = mr[i];
            ul.run(l); ur.run(r);
            if (c < 19000) { l = ul.lp; r = ur.lp; }
            cl.run(l); cr.run(r);
            double fade = 1 - smooth(57.0, 60.8, t);
            ml[i] = (float) (cl.hp * fade); mr[i] = (float) (cr.hp * fade);
        }
        // glue: gentle saturation, then a look-ahead peak limiter at -1 dBFS
        double drive = 1.4, ceil = Math.pow(10, -1.0 / 20);
        for (int i = 0; i < N; i++) { ml[i] = (float) (Math.tanh(ml[i] * drive) / drive); mr[i] = (float) (Math.tanh(mr[i] * drive) / drive); }
        int la = (int) (.005 * SR);
        double peakAll = 0;
        for (int i = 0; i < N; i++) peakAll = Math.max(peakAll, Math.max(Math.abs(ml[i]), Math.abs(mr[i])));
        double pre_gain = Double.parseDouble(System.getProperty("gain", "1.1"));
        double env = 1;
        float[] ol = new float[N], or = new float[N];
        double[] need = new double[N];
        for (int i = 0; i < N; i++) {
            double p = Math.max(Math.abs(ml[i]), Math.abs(mr[i])) * pre_gain;
            need[i] = p > ceil ? ceil / p : 1;
        }
        // minimum over the look-ahead window
        double[] gmin = new double[N];
        java.util.ArrayDeque<Integer> dq = new java.util.ArrayDeque<>();
        for (int i = 0; i < N + la; i++) {
            if (i < N) { while (!dq.isEmpty() && need[dq.peekLast()] >= need[i]) dq.pollLast(); dq.addLast(i); }
            int o = i - la;
            if (o >= 0) { while (dq.peekFirst() < o - la) dq.pollFirst(); gmin[o] = need[dq.peekFirst()]; }
        }
        double rel = Math.exp(-1 / (.08 * SR)), att = Math.exp(-1 / (.001 * SR));
        double peak = 0;
        for (int i = 0; i < N; i++) {
            double target = gmin[i];
            env = target < env ? att * env + (1 - att) * target : rel * env + (1 - rel) * target;
            env = Math.min(env, target);
            ol[i] = (float) (ml[i] * pre_gain * env); or[i] = (float) (mr[i] * pre_gain * env);
            peak = Math.max(peak, Math.max(Math.abs(ol[i]), Math.abs(or[i])));
        }
        System.out.printf("music: %.1f s, %d kicks, raw peak %.3f, out peak %.3f%n", LEN, KICKS.size(), peakAll, peak);
        try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(a[0]), 1 << 20))) {
            int bytes = N * 2 * 3;
            o.writeBytes("RIFF"); le32(o, 36 + bytes); o.writeBytes("WAVEfmt "); le32(o, 16); le16(o, 1); le16(o, 2);
            le32(o, SR); le32(o, SR * 6); le16(o, 6); le16(o, 24); o.writeBytes("data"); le32(o, bytes);
            for (int i = 0; i < N; i++) { s24(o, ol[i]); s24(o, or[i]); }
        }
    }
    static void le32(DataOutputStream o, int v) throws IOException { o.write(v); o.write(v >> 8); o.write(v >> 16); o.write(v >> 24); }
    static void le16(DataOutputStream o, int v) throws IOException { o.write(v); o.write(v >> 8); }
    static void s24(DataOutputStream o, float x) throws IOException {
        int v = (int) Math.round(Math.max(-1, Math.min(1, x)) * 8388607);
        o.write(v); o.write(v >> 8); o.write(v >> 16);
    }
}
