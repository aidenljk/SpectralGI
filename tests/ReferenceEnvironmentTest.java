package dev.spectralgi;

import dev.spectralgi.api.Environment;
import dev.spectralgi.api.FogVolume;
import dev.spectralgi.api.GraphicsProgram;
import java.util.List;

/** Reference ownership, live display controls, provider edits and a moving origin. */
public final class ReferenceEnvironmentTest {
    static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }

    public static void main(String[] args) {
        var state = new ReferenceEnvironment<String>();
        var controls = new ReferenceEnvironment.Controls(1, false, 30, true);
        String world = new String("lake");
        check(state.enter(world, 10) && state.belongsTo(world), "first camera");
        var source = new float[32];
        source[15] = 1; source[17] = .9f; source[18] = 42; source[25] = .35f;
        float[] camera = source.clone();
        check(state.replay(camera, controls, 0, 0) == null, "uncaptured");
        var cloud = new FogVolume(8, 65, 4, 1, 1, 1, .1f);
        var pack = GraphicsProgram.compile("spectralgi 1\npost=value*.5");
        var combined = pack.apply(Environment.from(source).fogVolumes(List.of(cloud))
                .impact(4, 64, 12, .25f, .75f).snapshot());
        state.freeze(camera, combined, controls, 0, 0);
        combined[18] = -1;
        camera[0] = 30; camera[15] = -1; camera[17] = 0; camera[18] = 430;
        camera[19] = 1; camera[23] = 128; camera[25] = 0; camera[26] = .5f; camera[27] = 4;
        check(!state.enter(world, 30), "same owner");
        var changed = state.replay(camera, controls, 1024, -1024);
        check(changed[0] == 30 && changed[19] == 1 && changed[23] == 128, "current viewpoint");
        check(changed[15] == 1 && changed[17] == .9f && changed[18] == 42 && changed[25] == .35f,
                "frozen sky and time");
        check(changed[26] == .5f && changed[27] == 4, "live exposure");
        check(changed[64] == -1020 && changed[66] == 1036, "local wave");
        check(Environment.from(changed).fogVolumes().getFirst().equals(new FogVolume(-1016, 65, 1028, 1, 1, 1, .1f)), "local fog");
        check(GraphicsProgram.embedded(changed).fingerprint().equals(pack.fingerprint()), "retained pack");
        changed[25] = 1;
        combined[18] = 42;
        var again = state.replay(camera, controls, 0, 0);
        check(again[25] == .35f && again[64] == 4 && again[66] == 12, "stable source");

        check(state.enter(world, 29) && state.replay(camera, controls, 0, 0) == null, "clock rewind while frozen");
        state.freeze(source, combined, controls, 0, 0);
        check(state.enter(new String("lake"), 30) && state.replay(camera, controls, 0, 0) == null,
                "a distinct world even at the same coordinates");
        for (var request : new ReferenceEnvironment.Controls[]{
                null, new ReferenceEnvironment.Controls(2, false, 30, true),
                new ReferenceEnvironment.Controls(1, true, 30, true),
                new ReferenceEnvironment.Controls(1, false, 45, true),
                new ReferenceEnvironment.Controls(1, false, 30, false)}) {
            state.freeze(source, combined, controls, 0, 0);
            check(state.replay(source, request, 0, 0) == null, "settings edit");
            check(state.replay(source, controls, 0, 0) == null, "obsolete cache");
        }
        for (int i = 28; i < 32; i++) {
            state.freeze(source, combined, controls, 0, 0);
            camera[i] = 1;
            check(state.replay(camera, controls, 0, 0) == null, "lighting control " + i);
            camera[i] = 0;
        }
        var override = Environment.from(source).exposure(0, 3).snapshot();
        state.freeze(source, override, controls, 0, 0);
        check(state.replay(source, controls, 0, 0)[27] == 3, "provider exposure");
        check(state.replay(camera, controls, 0, 0) == null, "allow provider to handle edited exposure");
        System.out.println("PASS reference sky, display, origin, environment edits, rewind and world ownership");
    }
}
