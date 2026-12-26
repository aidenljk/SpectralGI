package dev.spectralgi;

import dev.spectralgi.PostChain.Input;
import dev.spectralgi.PostChain.Plan;
import dev.spectralgi.PostChain.Stage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;

/** No Minecraft, GL or native libraries are needed to check pass selection. */
public final class PostChainTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    // Forward simulation of each possible start and each possible scene buffer.
    private static Plan simulate(List<Stage> stages, boolean[] history, boolean cleared, boolean depth) {
        int skipped = 0;
        next: for (int first = 0; first < stages.size(); skipped |= stages.get(first++).writes()) {
            int writes = 0, best = Integer.MAX_VALUE;
            Plan plan = null;
            Input input = Input.DISPLAY;
            for (Stage p : stages.subList(first, stages.size())) {
                if (!p.failure().isEmpty() || !depth && p.depth()) continue next;
                writes |= p.writes();
                if (p.input() == Input.SCENE || input == Input.DISPLAY) input = p.input();
            }
            candidate: for (int source : new int[]{0,3,1,2,4,5,6,7,8,9,10,11,12,13,14,15}) {
                int available = 1 << source, cost = 0;
                for (int i = 0; i < history.length; i++) if (history[i]) available |= writes & (1 << i);
                for (Stage p : stages.subList(first, stages.size())) {
                    for (int b : p.reads()) {
                        if ((available & (1 << b)) != 0) continue;
                        if (!cleared || (skipped & (1 << b)) != 0) continue candidate;
                        ++cost;
                    }
                    available |= p.writes();
                }
                if (cost < best) {
                    best = cost;
                    plan = new Plan(first, source, (writes & 1) != 0 ? 0 : source, input, "");
                }
            }
            if (plan != null) return plan;
        }
        return new Plan(stages.size(), 0, 0, Input.DISPLAY, "");
    }

    private static void randomChains() {
        var rnd = new Random(6031);
        for (int t = 0; t < 4096; ++t) {
            var list = new ArrayList<Stage>();
            boolean[] keep = new boolean[16];
            for (int k = 0; k < 16; ++k) keep[k] = rnd.nextInt(5) == 0;
            int count = rnd.nextInt(13);
            for (int i = 0; i < count; ++i) {
                int[] reads = rnd.ints(rnd.nextInt(6), 0, 16).toArray();
                int targets = rnd.nextInt(4), writes = 0;
                for (int k = 0; k < targets; ++k) writes |= 1 << rnd.nextInt(16);
                list.add(new Stage("composite" + i, writes, reads, rnd.nextBoolean(),
                        rnd.nextInt(8) == 0 ? "did not link" : "", Input.values()[rnd.nextInt(3)]));
            }
            for (int mode = 0; mode < 4; ++mode) {
                boolean cleared = (mode & 1) != 0, depth = mode > 1;
                Plan expected = simulate(list, keep, cleared, depth);
                Plan actual = PostChain.choose(list, keep, cleared, depth);
                check(actual.first() == expected.first() && actual.source() == expected.source()
                        && actual.output() == expected.output() && actual.input() == expected.input(),
                        "chain " + t + " " + mode + " got " + actual + " expected " + expected);
            }
        }
    }

    private static void directives() throws Exception {
        Path root = Files.createTempDirectory(Path.of("."), "post-chain-");
        Path dir = Files.createDirectories(root.resolve("Example/shaders"));
        Files.writeString(dir.resolve("composite.fsh"), """
                #version 120
                /* RENDERTARGETS: 3, 12 */
                /* DRAWBUFFERS: 0F */
                void main() { gl_FragData[0] = vec4(1); }
                """);
        Files.writeString(dir.resolve("composite1.fsh"), "void main() { gl_FragData[2000000000] = vec4(1); }");
        Files.writeString(dir.resolve("composite2.fsh"), "/* RENDERTARGETS: 9999999999999999999 */ void main() {}");
        Files.writeString(dir.resolve("shaders.properties"), "scale.composite=NaN 0 Infinity\n");
        Files.writeString(dir.resolve("final.fsh"), "void main() { gl_FragColor = vec4(1); }");
        var passes = ShaderPack.load(root, "Example", 0).passes;
        check(passes.size() == 4 && Arrays.equals(passes.get(0).drawBuffers, new int[]{0, 15}), "directive order");
        check(passes.get(0).scale == 1 && passes.get(0).offsetY == 0, "invalid viewport scale");
        for (int i : new int[]{1, 2}) check(!PostChain.stage(passes.get(i), Set.of(), "").failure().isEmpty(), "index " + i);
        check(PostChain.stage(passes.get(3), Set.of("colortex3"), "").writes() == 0, "final wrote history");
    }

    public static void main(String[] args) throws Exception {
        var failed = new Stage("composite", 20, new int[0], false, "did not link", Input.DISPLAY);
        var combine = new Stage("final", 0, new int[]{2, 4}, false, "", Input.DISPLAY);
        var history = new boolean[16];
        check(PostChain.choose(List.of(failed, combine), history, true, true).first() == 2, "missing intermediates");
        var a = new Stage("apply", 1, new int[]{3}, false, "", Input.LINEAR);
        var b = new Stage("fog", 8, new int[]{0}, true, "", Input.SCENE);
        Plan fallback = PostChain.choose(List.of(b, a), history, true, false);
        check(fallback.first() == 1 && fallback.output() == 0 && fallback.source() == 3
                && fallback.input() == Input.LINEAR, "depth fallback " + fallback);
        check(PostChain.input("vec3 faces, spaces, fragX;") == Input.DISPLAY, "incidental suffix");
        check(PostChain.input("vec3 applyACES(vec3 x)") == Input.SCENE, "ACES function");
        check(PostChain.input("vec3 AgX(vec3 x)") == Input.SCENE, "AgX function");
        check(PostChain.input("pow(v, 1.0 / 2.2)") == Input.LINEAR, "gamma");
        directives();
        randomChains();
        System.out.println("PASS 16,384 chain selections agree with forward simulation");
    }
}
