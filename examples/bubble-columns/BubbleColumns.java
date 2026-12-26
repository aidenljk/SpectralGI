package example;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.FrameBlocks;
import dev.spectralgi.api.FrameBlocks.Sample;
import dev.spectralgi.api.SpectralExtension;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Water elevators in the loaded world. Only the extension API and Java 21 are needed. */
public final class BubbleColumns implements SpectralExtension {
    private static final Comparator<Sample> ORDER = Comparator.comparingInt(Sample::x)
            .thenComparingInt(Sample::z).thenComparingInt(Sample::y);
    private List<Sample> blocks = List.of();
    private Frame last;
    private long previousTick = Long.MIN_VALUE;

    private static boolean sinks(Sample block) {
        return Boolean.parseBoolean(block.properties().get("drag"));
    }

    private void refresh(Frame frame, FrameBlocks view) {
        boolean rewind = frame.tick() < previousTick;
        previousTick = frame.tick();
        if (!rewind && last != null && last.dimension().equals(frame.dimension()) &&
                frame.tick() >= last.tick() && frame.tick() - last.tick() < 5 &&
                Math.abs(frame.x()-last.x()) < 3 && Math.abs(frame.y()-last.y()) < 3 &&
                Math.abs(frame.z()-last.z()) < 3) return;
        blocks = view.nearest("minecraft:bubble_column", 24, FogVolume.LIMIT / 2)
                .stream().sorted(ORDER).toList();
        last = frame;
    }

    @Override public void environment(Frame frame, Environment environment, FrameBlocks view) {
        refresh(frame, view);
        if (blocks.isEmpty()) return;
        var air = environment.bubbles();
        var clouds = new ArrayList<>(air.volumes());
        // Match neighbouring blocks into uninterrupted upward or downward runs.
        for (int i = 0; i < blocks.size();) {
            var base = blocks.get(i++);
            int height = 1;
            while (i < blocks.size()) {
                var next = blocks.get(i);
                if (next.x() != base.x() || next.z() != base.z() || next.y() != base.y() + height ||
                        sinks(next) != sinks(base)) break;
                height++;
                i++;
            }
            if (clouds.size() + height*2 <= FogVolume.LIMIT) column(clouds, frame, base, height);
        }
        environment.bubbles(air.withVolumes(clouds));
    }

    private static void column(List<FogVolume> out, Frame frame, Sample bottom, int height) {
        double x = bottom.x() - frame.originX() + .5;
        double z = bottom.z() - frame.originZ() + .5;
        double seconds = (frame.tick() + (double)frame.fraction()) / 20.;
        double phase = (bottom.x()*31L + bottom.z()*47L & 255) / 256.;
        boolean down = sinks(bottom);
        // Each parcel keeps its list slot. Fade at both ends of the loop.
        for (int k = 0; k < 2*height; k++) {
            double t = seconds * (down ? 1.7 : 2.1) + .5*k + phase;
            double h = t - height * Math.floor(t/height);
            double y = bottom.y() + (down ? height-h : h);
            double fade = Math.min(1, Math.min(h,height-h) * 2.5);
            double angle = 2*Math.PI*phase + 2.4*k + h*2.7;
            float radius = (float)(.36 + .065*Math.sin(h*2.2 + k));
            out.add(new FogVolume((float)(x+.12*Math.cos(angle)), (float)y, (float)(z+.12*Math.sin(angle)),
                    radius, .57f, radius, (float)(1.65 * fade*fade * (3-2*fade))));
        }
    }
}
