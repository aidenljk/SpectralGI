package dev.spectralgi;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Select the longest usable end of a composite chain from linked sampler information. */
final class PostChain {
    enum Input { DISPLAY, LINEAR, SCENE }
    record Plan(int first, int source, int output, Input input, String reason) {}
    record Stage(String name, int writes, int[] reads, boolean depth, String failure, Input input) {}

    static final Set<String> DEPTH = Set.of("depthtex0", "depthtex1", "depthtex2", "gdepthtex");
    private static final int[] PREFERENCE = {0, 3, 1, 2, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
    private static final Pattern TONEMAP = Pattern.compile(
            "(?i:tonemap|uncharted|reinhard|filmic|lottes|hable|(?<![a-z0-9])(?:aces|agx))|[a-z](?:ACES|AgX)");
    private static final Pattern GAMMA = Pattern.compile(
            "1(?:\\.0)?\\s*/\\s*2\\.2|0\\.4545|tosrgb|srgb_encode|gamma", Pattern.CASE_INSENSITIVE);

    private PostChain() {}

    static Input input(String code) {
        if (TONEMAP.matcher(code).find()) return Input.SCENE;
        return GAMMA.matcher(code).find() ? Input.LINEAR : Input.DISPLAY;
    }

    static Stage stage(ShaderPack.Pass pass, Set<String> samplers, String failure) {
        int writes = 0;
        // A final pass draws to the application framebuffer. Its output
        // cannot supply a persistent colortex on the next frame.
        if (!pass.isFinal) for (int b : pass.drawBuffers) {
            if (b < 0 || b >= 16) failure = "unsupported render target " + b;
            else if ((writes & (1 << b)) != 0) failure = "duplicate render target " + b;
            else writes |= 1 << b;
        }
        int[] reads = samplers.stream().mapToInt(ShaderPack::colortex).filter(b -> b >= 0).toArray();
        return new Stage(pass.name, writes, reads, samplers.stream().anyMatch(DEPTH::contains),
                failure, input(pass.active));
    }

    /** A failed link still owns its declared outputs. A later pass can
     * consume one such texture as the scene colour, never two. */
    static Plan choose(List<Stage> stages, boolean[] persistent, boolean allowCleared, boolean hasDepth) {
        int n = stages.size(), kept = 0;
        for (int i = 0; i < 16; i++) if (persistent[i]) kept |= 1 << i;
        int[] before = new int[n + 1];
        for (int i = 0; i < n; ++i) before[i + 1] = before[i] | stages.get(i).writes;

        // Going backwards, each write satisfies every subsequent read
        // up to the next write. Count aliases separately to prefer the
        // scene buffer that avoids the most reads of a cleared texture.
        int[] needed = new int[16];
        int writes = 0;
        Plan best = new Plan(n, 0, 0, Input.DISPLAY, "");
        String reason = "";
        Input input = Input.DISPLAY;
        for (int i = n - 1; i >= 0; --i) {
            Stage p = stages.get(i);
            if (!p.failure.isEmpty() || (!hasDepth && p.depth)) {
                if (reason.isEmpty()) reason = p.name + " " + (p.failure.isEmpty() ? "reads depth" : p.failure);
                break;
            }
            if (p.input.ordinal() > input.ordinal()) input = p.input;
            writes |= p.writes;
            for (int b = 0; b < 16; b++) if ((p.writes & (1 << b)) != 0) needed[b] = 0;
            for (int b : p.reads) ++needed[b];

            int external = 0, preferred = 0, most = 0;
            for (int b : PREFERENCE) {
                if (needed[b] == 0 || (kept & writes & (1 << b)) != 0) continue;
                external |= 1 << b;
                if (needed[b] > most) {
                    preferred = b;
                    most = needed[b];
                }
            }
            int required = allowCleared ? external & before[i] : external;
            if (Integer.bitCount(required) > 1) {
                if (reason.isEmpty()) reason = p.name + " needs independent inputs " + names(required);
                // An earlier composite may provide the extra inputs.
                continue;
            }
            int source = required == 0 ? preferred : Integer.numberOfTrailingZeros(required);
            int output = (writes & 1) != 0 ? 0 : source;
            best = new Plan(i, source, output, input, "");
            reason = "";
        }
        return new Plan(best.first, best.source, best.output, best.input, reason);
    }

    private static String names(int mask) {
        var list = new java.util.StringJoiner(", ");
        for (int i = 0; i < 16; i++) if ((mask & (1 << i)) != 0) list.add("colortex" + i);
        return list.toString();
    }
}
