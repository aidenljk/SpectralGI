package dev.spectralgi;

import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.ModelSurface;
import dev.spectralgi.api.Pigment;
import java.util.ArrayList;
import java.util.List;

public final class ModelPaletteTest {
    static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    static void invalid(Runnable r) {
        try { r.run(); throw new AssertionError("invalid model finish accepted"); }
        catch (IllegalArgumentException expected) { }
    }

    static float[] quad(double degrees, float width, float height) {
        var p = new float[36];
        double a = Math.toRadians(degrees);
        for (int k = 0; k < 4; k++) {
            float y = k >= 2 ? height : 0;
            p[9*k] = -54.25f + (k == 1 || k == 2 ? width : 0);
            p[9*k+1] = 62 + (float)(y * Math.cos(a));
            p[9*k+2] = 113 + (float)(y * Math.sin(a));
        }
        return p;
    }

    public static void main(String[] args) {
        ModelPalette.Selector standard = (id, part, current) -> current;
        var bell = ModelPalette.select("minecraft:bell", standard);
        check(bell.body() == new ModelSurface.Conductor(ModelSurface.Metal.GOLD, .39f).material()
                && bell.small() == bell.body(), "all bell faces");
        var box = ModelPalette.select("minecraft:chest", standard);
        var bed = ModelPalette.select("minecraft:cyan_bed", standard);
        check(box.body() == ModelPalette.select("minecraft:trapped_chest", standard).body(), "trapped body");
        check(ModelPalette.select("minecraft:ender_chest", standard).body() == 4, "stone case");
        check(Pigment.attached(box.body()) == Pigment.PINE_WOOD, "chest pigment");
        check(MaterialTexture.grain(box.body()) > .19f, "wood grain");
        check(Pigment.attached(bed.body()) == Pigment.WHITE_COTTON && MaterialTexture.sheen(bed.body()) > .74f, "fabric");
        for (int i = 0; i < 360; i++) {
            check(box.material(quad(i, .125f, .25f)) == box.small(), "rotated latch");
            check(box.material(quad(i, .875f, .3125f)) == box.body(), "rotated lid");
            check(bed.material(quad(i, .1875f, .1875f)) == bed.small(), "bed leg");
            check(bed.material(quad(i, .375f, 1)) == bed.body(), "mattress");
        }
        for (var m : ModelSurface.Metal.values()) {
            for (int smooth = 0; smooth < 256; smooth++) {
                int word = new ModelSurface.Conductor(m, 1 - smooth / 255f).material();
                check((word & 65535) == 0x5a04 && (word >>> 16 & 255) == smooth && word >>> 24 == m.id()+8,
                        "metal encoding");
                check(MaterialTexture.grain(word) == 0 && MaterialTexture.sheen(word) == 0 &&
                        Pigment.attached(word) == Pigment.GENERIC, "metal aliased another finish");
            }
        }
        var calls = new ArrayList<ModelSurface.Part>();
        var replaced = ModelPalette.select("minecraft:chest", (id, part, before) -> {
            calls.add(part);
            return part == ModelSurface.Part.LATCH ? ModelSurface.PLAIN : before;
        });
        check(replaced.small() == 4 && replaced.body() == box.body(), "latch override");
        check(calls.equals(List.of(ModelSurface.Part.BODY, ModelSurface.Part.LATCH)), "part list");
        invalid(() -> new ModelSurface.Wood(Pigment.GENERIC, MaterialTexture.GrainAxis.NONE, .4f));
        invalid(() -> new ModelSurface.Fabric(Pigment.GENERIC, 1.1f));
        invalid(() -> new ModelSurface.Conductor(ModelSurface.Metal.GOLD, Float.NaN));
        System.out.println("PASS block model finishes and rotated parts");
    }
}
