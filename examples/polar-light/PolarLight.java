package example;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.LeafOptics;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.SpectralExtension;
import java.util.Arrays;

/** A client mod requiring only the public Spectral GI API at compile time. */
public final class PolarLight implements SpectralExtension {
    private static final GraphicsProgram LIGHT = GraphicsProgram.compile("""
            spectralgi 1
            # A faint violet band below the northern lights, including in water and indirect light.
            let band = smoothstep(.035, .18, dir.y) * smoothstep(.44, .2, dir.y)
            sky = value + vec3(.0012,.00045,.0025) * band * smoothstep(-.05,-.28,sun.y)
            # Cool the shadows, with less effect on bright highlights.
            post = value * mix(vec3(.94,1,1.06), 1, smoothstep(.08,.55,luma(value)))
            """);

    @Override public void environment(Frame frame, Environment env) {
        if (!frame.dimension().equals("minecraft:overworld")) return;
        env.night(1.5f, 2.4f).clouds(true, .28f, 208, 55, 1.2f);
    }
    @Override public GraphicsProgram graphics(Frame frame) {
        return frame.dimension().equals("minecraft:overworld") ? LIGHT : GraphicsProgram.EMPTY;
    }
    @Override public LeafOptics leafOptics(String sprite, LeafOptics current) {
        return sprite.equals("example:block/silver_aspen_leaves") ? LeafOptics.ASPEN : current;
    }
    @Override public MaterialMode material(String sprite) {
        return switch (sprite) {
            case "minecraft:block/amethyst_block" -> MaterialMode.EMITTER;
            case "minecraft:block/iron_block" -> MaterialMode.EDIT;
            default -> MaterialMode.SKIP;
        };
    }
    @Override public void texture(MaterialTexture t) {
        if (t.authoredSpecular()) return;
        if (t.id().equals("minecraft:block/iron_block")) {
            Arrays.fill(t.specular(), MaterialTexture.spec(.19f, 230, 0, 255));
        } else {
            for (int i = 0; i < t.specular().length; ++i) {
                int blue = t.albedo()[i] >>> 16 & 255;
                int light = Math.clamp((blue - 172) * 2, 0, 150);
                t.specular()[i] = MaterialTexture.spec(.23f, 12, 0, light);
            }
        }
    }
}
