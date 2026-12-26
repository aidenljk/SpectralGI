package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.GraphicsProgram;
import dev.spectralgi.api.SnowCoating;
import java.util.Arrays;

/** Frame boundary checks with independent provider and file revisions. */
public final class LivePackTest {
    static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    static GraphicsProgram pack(String source) {
        return GraphicsProgram.compile("spectralgi 1\n" + source);
    }

    static GraphicsProgram full() {
        String expression = "sin(value)" + "+1".repeat(39);
        StringBuilder source = new StringBuilder();
        for (var stage : GraphicsProgram.Stage.values()) {
            if (stage == GraphicsProgram.Stage.FROST) break;
            source.append(stage.id()).append('=').append(expression).append('\n');
        }
        return pack(source + "frost=sin(value)" + "+1".repeat(34));
    }

    static void checkSame(GraphicsProgram a, GraphicsProgram b) {
        check(Arrays.equals(a.apply(new float[32]), b.apply(new float[32])), "wrong combined program");
    }

    public static void main(String[] args) {
        var hot = new LivePack();
        var empty = GraphicsProgram.EMPTY;
        var provider = pack("sky = value * .2");
        var next = pack("sky = value * .6");
        var cold = pack("snow = 0");
        var first = pack("post = value * .5");
        var other = pack("spectrum = value");
        var scene = Environment.from(new float[32]).snowCoating(new SnowCoating(.2f, 140)).snapshot();

        hot.request(provider, first);
        check(hot.previous() == null, "cold start");
        hot.presented();
        check(hot.previous() == null, "accepted file");
        var waiting = hot.request(next, cold);
        checkSame(waiting, next.overlay(cold));
        checkSame(hot.previous(), next.overlay(first));
        var view = hot.continueWithPrevious(waiting.apply(scene));
        check(Arrays.equals(view, next.overlay(first).apply(scene)), "lost frame data during staged change");
        checkSame(hot.current(), next.overlay(first));

        // A second edit can arrive while the first is still being linked.
        hot.request(next, other);
        checkSame(hot.previous(), next.overlay(first));
        check(hot.current().requiresSpectralWalk(), "new transport");
        hot.presented();
        hot.request(next, empty);
        checkSame(hot.previous(), next.overlay(other));
        hot.presented();
        check(hot.request(next, empty) == next && hot.previous() == null, "remove pack");

        hot.request(pack("sky=value\nsnow=0"), first);
        check(hot.previous() == null, "provider shape changed");
        hot.reset();
        hot.request(pack("post=value"), empty);
        hot.presented();
        hot.request(pack("post=tap(uv)"), cold);
        check(hot.previous() == null, "post image dependency");

        // The overlay can exceed the word count even when the two
        // independently valid inputs fit their own archive limits.
        var base = full();
        hot.reset();
        checkSame(hot.request(base, cold), base);
        check(hot.error() != null && hot.previous() == null, "overflow on initial load");
        var compatible = pack("sky=value*.8");
        hot.request(base, compatible);
        check(hot.error() == null, "valid replacement");
        hot.presented();
        checkSame(hot.request(base, cold), base.overlay(compatible));
        check(hot.error() != null && hot.previous() == null, "recovered last good local override");
        hot.request(next, cold);
        check(hot.error() == null, "provider shrank");
        hot.presented();
        hot.reset();
        check(hot.current().isEmpty() && hot.previous() == null, "renderer close");
        System.out.println("PASS local pack swap, provider revisions and overflow recovery");
    }
}
