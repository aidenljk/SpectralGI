import dev.spectralgi.api.DiffusionProfile;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.SpectralExtension.MaterialMode;
import example.MineralLight;
import java.util.Arrays;
import java.util.Optional;

/** Load the example against the portable API, without a game atlas. */
public final class MineralLightTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        var provider = new MineralLight();
        var first = Optional.of(new DiffusionProfile(.05, .05, .05, .75, false));
        check(provider.diffusion("other:block/calcite", first).equals(first), "unrelated override");
        int reference = 0;
        for (String face : new String[]{"side", "top", "bottom"}) {
            String name = "minecraft:block/quartz_block_" + face;
            var profile = provider.diffusion(name, first).orElseThrow();
            check(profile.blue() > profile.red() && !profile.masked(), "cold quartz");
            if (reference == 0) reference = profile.material();
            check(profile.material() == reference && provider.material(name) == MaterialMode.SKIP, "quartz seam");
        }
        String name = "minecraft:block/calcite";
        check(provider.material(name) == MaterialMode.EDIT && provider.diffusion(name, first).orElseThrow().masked(),
                "calcite needs a map");
        int[] albedo = {0xff000000, 0xffaaaaaa, -1};
        for (boolean authored : new boolean[]{false, true}) {
            int[] spec = {0x6a0357df, 0xff00e60a, 0x0000097f};
            int[] original = spec.clone();
            provider.texture(new MaterialTexture(name, 3, 1, authored, false, albedo, spec, new int[3]));
            if (authored) check(Arrays.equals(spec, original), "existing resource pack");
            else {
                for (int i = 0; i < spec.length; ++i)
                    check(((spec[i] ^ original[i]) & 0xff00ffff) == 0, "other LabPBR channels");
                check((spec[0] >>> 16 & 255) == 65 && (spec[1] >>> 16 & 255) == 125
                        && (spec[2] >>> 16 & 255) == 255, "porosity to diffusion transition");
            }
        }
        System.out.println("PASS mineral light, shared charts and authored map priority");
    }
}
