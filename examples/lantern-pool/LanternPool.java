package example;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.MaterialGraph;
import dev.spectralgi.api.SpectralExtension;
import java.util.Optional;
import static dev.spectralgi.api.MaterialGraph.Input.*;
import static dev.spectralgi.api.MaterialGraph.Output.EMISSION;

/** A moon window crossed by three reeds. The opaque frame still reflects light. */
public final class LanternPool implements SpectralExtension {
    private static MaterialGraph.Scalar reed(MaterialGraph.Scalar x, MaterialGraph.Scalar y,
                                           float left, float tip, float bend) {
        var h = y.add(-tip);
        var u = x.add(-left).add(h.multiply(h).multiply(bend)).add(h.multiply(-.16f));
        var head = u.multiply(u).multiply(7).add(h.multiply(h));
        var stem = u.abs().smoothstep(.012f, .024f).complement().multiply(h.smoothstep(-.01f, .01f));
        return head.smoothstep(.003f, .006f).complement().max(stem);
    }

    private static MaterialGraph.Instance paper() {
        var g = new MaterialGraph.Builder();
        var x = g.input(U).add(-.5f);
        var y = g.input(V).add(-.47f);
        var disk = x.multiply(x).add(y.multiply(y)).smoothstep(.122f, .147f).complement();
        var reeds = reed(x,y,-.2f,-.015f,.35f).max(reed(x,y,-.064f,-.14f,.53f))
                .max(reed(x,y,.19f,.065f,.88f));
        var fibre = g.input(LUMINANCE).multiply(.38f).add(.62f);
        var power = g.parameter("power", .26f, 0, 1);
        return g.output(EMISSION, disk.multiply(reeds.complement()).multiply(fibre).multiply(power))
                .compile().instance();
    }

    private static final MaterialGraph.Instance GOLD = paper();
    private static final MaterialGraph.Instance PEACH = GOLD.with("power", .18f);

    @Override public Optional<MaterialGraph.Instance> materialGraph(String sprite) {
        return switch (sprite) {
            case "minecraft:block/yellow_terracotta" -> Optional.of(GOLD);
            case "minecraft:block/orange_terracotta" -> Optional.of(PEACH);
            default -> Optional.empty();
        };
    }

    @Override public void environment(Frame frame, Environment env) {
        // Preserve the clock, moon diameter, phase, weather and camera exposure.
        if ("minecraft:overworld".equals(frame.dimension())) {
            env.stellarSky(true).naturalWater(true).waves(true, .13f + .19f*frame.rain());
        }
    }
}
