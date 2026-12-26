package example;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.SpectralExtension;
import java.util.ArrayList;

/** A small rising plume, with no game classes or mutable particle state. */
public final class SpringMist implements SpectralExtension {
    private static final int COUNT = 9;
    private final double x, y, z;

    public SpringMist() {
        String[] centre = System.getProperty("spectralgi.spring", "0,63,0").split(",", -1);
        if (centre.length != 3) throw new IllegalArgumentException("Expected -Dspectralgi.spring=x,y,z");
        x = Double.parseDouble(centre[0]);
        y = Double.parseDouble(centre[1]);
        z = Double.parseDouble(centre[2]);
        if (!(Math.abs(x) <= 30_000_000 && Math.abs(z) <= 30_000_000 && Math.abs(y) <= 100_000))
            throw new IllegalArgumentException("Spring outside the world");
    }

    @Override public void environment(Frame frame, Environment env) {
        if (!frame.dimension().equals("minecraft:overworld") ||
                Math.abs(frame.x()-x) > 256 || Math.abs(frame.z()-z) > 256) return;
        var existing = env.fogVolumes();
        if (existing.size()+COUNT > FogVolume.LIMIT) return;
        var volumes = new ArrayList<>(existing);
        double time = (frame.tick() + (double)frame.fraction()) / 20;
        // Fixed slots let the shutter track the same puff between captured frames.
        for (int i = 0; i < COUNT; i++) {
            double phase = time / 5 + (double)i / COUNT;
            double age = phase - Math.floor(phase);
            double radius = .52 + .92*age;
            double pulse = Math.sin(Math.PI * age);
            double drift = age*age + .33*age*Math.sin(1.7*time - 5*age);
            double curl = .46*age*Math.sin(2.3*time - 7*age);
            // Fade both ends before recycling a slot. Let the plume spread as it rises.
            volumes.add(new FogVolume((float)(x-frame.originX()+drift), (float)(y+2.8*age),
                    (float)(z-frame.originZ()+curl), (float)radius, (float)(.8*radius), (float)radius,
                    (float)(.085*pulse*pulse / (radius*radius))));
        }
        env.fogVolumes(volumes);
    }
}
