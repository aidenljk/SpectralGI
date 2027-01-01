package example;

import dev.spectralgi.api.MaterialGraph;
import dev.spectralgi.api.SpectralExtension;
import java.util.Optional;
import static dev.spectralgi.api.MaterialGraph.Input.*;
import static dev.spectralgi.api.MaterialGraph.Output.*;

/** Embossed slip under a clear glaze. Evaluated once per sprite, even in a large build. */
public final class Celadon implements SpectralExtension {
    private static MaterialGraph kiln() {
        var g = new MaterialGraph.Builder();
        var polish = g.parameter("roughness", .19f, .08f, .65f);
        var depth = g.parameter("relief", .018f, 0, .08f);
        var u = g.input(U).add(-.5f);
        var v = g.input(V).add(-.5f);
        var border = u.abs().max(v.abs()).smoothstep(.416f, .5f);
        var radius2 = u.multiply(u).add(v.multiply(v));
        // Four petals. The band dips where it meets the outer rim.
        var petals = u.multiply(v).abs().multiply(1.18f).add(radius2.multiply(-1))
                .add(.055f).smoothstep(-.012f, .012f);
        var rim = radius2.add(-.158f).abs().smoothstep(.004f, .031f).complement();
        var slip = petals.multiply(.55f).add(rim.multiply(.18f)).add(.25f);
        var grain = g.input(LUMINANCE).multiply(.044f);
        var height = slip.add(grain).multiply(border.complement());
        return g.output(MaterialGraph.Output.ROUGHNESS, polish.add(grain).add(border.multiply(.4f)))
                .output(REFLECTANCE, g.constant(.043f))
                .output(MaterialGraph.Output.OCCLUSION, border.multiply(-.25f).add(1))
                .relief(height, depth).compile();
    }

    private static final MaterialGraph.Instance JADE = kiln().instance();
    private static final MaterialGraph.Instance MILK = JADE.with("roughness", .29f).with("relief", .011f);
    private static final MaterialGraph.Instance INK = JADE.with("roughness", .12f).with("relief", .024f);

    @Override public Optional<MaterialGraph.Instance> materialGraph(String sprite) {
        return switch (sprite) {
            case "minecraft:block/cyan_terracotta", "minecraft:block/green_terracotta" -> Optional.of(JADE);
            case "minecraft:block/white_terracotta" -> Optional.of(MILK);
            case "minecraft:block/blue_terracotta" -> Optional.of(INK);
            default -> Optional.empty();
        };
    }
}
