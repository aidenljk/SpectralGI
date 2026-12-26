package dev.spectralgi;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * One row per synchronous, headless render call. A sequence advances
 * geometry once per timestamp. Subsequent draws at that timestamp have
 * different costs and must not be pooled with moving frames.
 */
final class LiveTimings implements AutoCloseable {
    enum Output {
        PNG, TIMINGS, BOTH;
        static Output parse(String value) {
            return switch (value) {
                case "png" -> PNG;
                case "timings" -> TIMINGS;
                case "both" -> BOTH;
                default -> throw new IllegalArgumentException("Expected --output png, timings or both");
            };
        }

        LiveTimings open(Path target, boolean sequence, int[] internal, int[] size) throws IOException {
            if (this == PNG) return null;
            Path file = sequence ? target.resolve("timings.csv")
                    : this == BOTH ? target.resolveSibling(target.getFileName()+".csv") : target;
            Files.createDirectories(file.toAbsolutePath().getParent());
            var out = Files.newBufferedWriter(file, StandardOpenOption.CREATE_NEW);
            try { return new LiveTimings(out,internal,size); }
            catch (IOException e) { out.close(); throw e; }
        }
    }

    private static final class Totals {
        long n;
        double gpu, wall;
        void add(double device, double elapsed) { n++; gpu += device; wall += elapsed; }
        void report(String name) {
            if (n != 0) System.out.printf(Locale.ROOT,
                    "%s: %d draws, mean GPU %.3f ms, mean wall %.3f ms%n", name,n,gpu/n,wall/n);
        }
    }

    private final BufferedWriter out;
    private final String sizes;
    private final Totals advance = new Totals(), hold = new Totals();

    private LiveTimings(BufferedWriter out, int[] internal, int[] size) throws IOException {
        this.out = out;
        sizes = ","+internal[0]+","+internal[1]+","+size[0]+","+size[1];
        out.write("frame,seconds,pass,phase,gpu_ms,prepare_ms,draw_ms,wall_ms,exposure,medium,in_w,in_h,out_w,out_h\n");
    }

    void draw(int frame, double seconds, int pass, boolean first, double gpu,
              long preparation, long duration, float exposure, int medium) throws IOException {
        // The first target is held through warmup, even for a moving shot.
        boolean moved = pass == 0 && !first;
        String phase = pass < 0 ? "warmup" : moved ? "advance" : "hold";
        double wall = (preparation + duration) * 1e-6;
        if (pass >= 0) (moved ? advance : hold).add(gpu,wall);
        out.write(frame+","+seconds+","+pass+","+phase+","+gpu+","+preparation*1e-6+","+duration*1e-6+
                ","+wall+","+exposure+","+Integer.toUnsignedString(medium)+sizes+"\n");
    }

    @Override public void close() throws IOException {
        out.close();
        advance.report("Advance");
        hold.report("Hold");
    }
}
