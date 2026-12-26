package dev.spectralgi;

import dev.spectralgi.api.GraphicsProgram;
import java.nio.file.Files;
import java.nio.file.Path;

/** End-to-end test of no-image timings, sub-frame probe, first-frame warmup and settled draws. */
public final class LiveTimingTest {
    private static void check(boolean result, String info) { if (!result) throw new AssertionError(info); }

    private static void transport() {
        var empty = GraphicsProgram.EMPTY;
        var continuous = GraphicsProgram.compile("spectralgi 1\nspectrum=.8*value");
        var roulette = GraphicsProgram.compile("spectralgi 1\nroulette=.7");
        int base = 7 | 8 | 128 | 256 | 512;
        int full = 1 | 4 | 8 | NativeBridge.SPECTRAL_WALK;
        check(LivePreview.transport(null, null).flags(base, empty) == base, "RGB default");
        check(LivePreview.transport(null, "full").flags(base, empty) == full, "explicit full spectrum");
        check(LivePreview.transport("spectral", null).flags(base, empty) == full, "spectral default");
        check(LivePreview.transport("rgb", null).flags(base, continuous) == full, "pack spectrum");
        check(LiveTransport.selected(false, 1).flags(base, empty) == base, "game RGB");
        check(LiveTransport.selected(true, 1).flags(base, empty) == (full | NativeBridge.SPECTRAL_BALANCED), "game budget");
        check(LivePreview.transport(null, "fast").flags(base, empty) == (full | NativeBridge.SPECTRAL_FAST), "fast selection");
        check(LiveTransport.FAST.flags(base, roulette) == full, "pack owns roulette");
        check(LiveTransport.BALANCED.flags(base | 32, empty) == (full | 32), "reference always full");
        for (String[] bad : new String[][]{{"rgb","fast"},{"rgb","balanced"},{null,"rgb"},{"coarse","full"}}) {
            try { LivePreview.transport(bad[0],bad[1]); throw new AssertionError("invalid transport"); }
            catch (IllegalArgumentException expected) {}
        }
    }

    public static void main(String[] args) throws Exception {
        transport();
        for (String[] bad : new String[][]{{"--transport","fast"},{"--dispersion","3"},{"--size","1x1"}}) {
            try {
                Headless.main(new String[]{"warmup",bad[0],bad[1]});
                throw new AssertionError("invalid warmup " + bad[0]);
            } catch (IllegalArgumentException expected) {}
        }
        Headless.main(new String[]{"warmup", "--transport", "rgb", "--dispersion", "off"});
        check(LivePreview.exposure("captured",.875f) == .875f && LivePreview.exposure("auto",.875f) == 0 &&
                LivePreview.exposure(null,.875f) < 0, "meter policy");
        for (String invalid : new String[]{"NaN","Infinity","-1","0","4097","captured"}) {
            try {
                LivePreview.exposure(invalid, 0);
                throw new AssertionError("invalid gain accepted " + invalid);
            } catch (IllegalArgumentException expected) {}
        }
        Path base = Files.createTempDirectory(Path.of("."),"live-times-");
        Path source = base.resolve("dive");
        var scene = RecordingReplayTest.lake();
        float[] c = scene.camera.clone();
        c[1] = 5.2f;
        try (var writer = RecordingWriter.create(source,scene)) {
            writer.frame(0,c,0,0,1);
            c[1] = 2;
            c[19] = 1;
            writer.frame(1,c,0,0,1);
            writer.finish();
        }
        Path run = base.resolve("timed");
        Headless.main(new String[]{"sequence",source.toString(),run.toString(),"--fps","2","--warmup","2",
                "--exposure","3.125","--passes","3","--output","timings","--interpolate","on",
                "--bounces","5","--dispersion","off"});
        try (var files = Files.list(run)) { check(files.count()==1,"timings-only wrote unwanted images"); }
        var rows = Files.readAllLines(run.resolve("timings.csv"));
        check(rows.size()==12,"expected header and 11 draws");
        for (int i=0; i<11; ++i) {
            int frame = Math.max(0,i-2)/3;
            int pass = (i-2)%3;
            String phase = pass<0 ? "warmup" : frame==0 || pass>0 ? "hold" : "advance";
            var fields = rows.get(i+1).split(",");
            check(fields.length==14 && Integer.parseInt(fields[0])==frame && Double.parseDouble(fields[1])==frame*.5 &&
                    Integer.parseInt(fields[2])==pass && fields[3].equals(phase),"wrong draw "+i);
            check(Float.parseFloat(fields[8]) == 3.125f,"exposure changed on draw " + i + ": " + fields[8]);
            double gpu = Double.parseDouble(fields[4]), prepare = Double.parseDouble(fields[5]);
            double draw = Double.parseDouble(fields[6]), wall = Double.parseDouble(fields[7]);
            check(gpu>0 && draw>0 && Math.abs(wall-prepare-draw)<1e-6 && prepare>=0,"invalid duration");
            check((prepare>0)==(i==0 || phase.equals("advance")),"duplicate scene preparation");
            check(Double.parseDouble(fields[8])>=0 && Integer.parseUnsignedInt(fields[9])==(frame==0?0:3),
                    "underwater transition "+rows.get(i+1));
            for (int k=10; k<14; k++) check(Integer.parseInt(fields[k])==RecordingReplayTest.SIDE,"dimensions");
        }
        Path file = base.resolve("still.png"), linear = base.resolve("preview.exr");
        Headless.main(new String[]{"preview",source.resolve("base.sgscene").toString(),file.toString(),
                "--exposure","1.625","--warmup","1","--frames","3","--output","both","--linear",linear.toString()});
        var hdr = FilmImage.rgb(linear);
        check(hdr.width()==RecordingReplayTest.SIDE && hdr.height()==RecordingReplayTest.SIDE,"HDR dimensions");
        for(float value:hdr.pixels()) check(Float.isFinite(value),"nonfinite reconstruction");
        byte[] locked = Files.readAllBytes(linear);
        try {
            Headless.main(new String[]{"preview",source.resolve("base.sgscene").toString(),
                    base.resolve("new.png").toString(),"--linear",linear.toString()});
            throw new AssertionError("Overwrote an existing EXR");
        } catch(java.io.IOException expected) {
            check(java.util.Arrays.equals(locked,Files.readAllBytes(linear)),"changed existing EXR");
        }
        check(Files.size(file)>0 && Files.readAllLines(base.resolve("still.png.csv")).size()==5,"still and CSV");
        for (String row : Files.readAllLines(base.resolve("still.png.csv")).subList(1,5))
            check(Float.parseFloat(row.split(",")[8]) == 1.625f, "still meter");
        System.out.println("PASS live render timings, holds, interpolated dive, CSV-only and sidecar");
    }
}
