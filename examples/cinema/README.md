# Direct a moving boat from Java

This example consumes one captured scene and creates a recording for
both renderers. No game assets are included. The input must contain only
one moving entity, a boat facing +Z, on open water in the coast QA world.
Capture the `wake` shot with the new pressure solver. The example checks
the entity bounds before moving any corners.

Run these commands from the repository root, with a JDK 21 or newer.
Use **only a disposable QA copy** for the first command. It controls the
clock, teleports the spectator, summons boats and removes the test boats.
The remaining commands read the captured file without starting Minecraft.
Choose fresh paths on subsequent runs.

```powershell
$jar = "build/libs/spectralgi-0.5.0.jar"
./tools/qa/shots.ps1 -Runs lake -Shots shots-ripples.txt -Full
java -cp $jar examples/cinema/WakeDirector.java build/qa/lake/wake.sgscene build/qa/turn 30 1
java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless sequence build/qa/turn build/qa/preview --size 1280x720 --transport spectral --sampling balanced --dlss quality --fps 30 --passes 4
java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless cinema build/qa/turn turn-pt --fps 30 --size 1280x720 --samples 128 --integrator path --denoiser oidn --output png
```

The last two arguments of `WakeDirector` select the recording rate and
pressure gain. A gain of zero gives a matched control. The demonstration
uses a circular arc, then slows to a stop. The motion is scripted, including
a small bank. Boat geometry and the pressure history use the same continuous
path. The [wave solver](../../docs/water.md#moving-hulls) produces the
displacement, normals, reflection and aerated surface.

The mutable mesh buffer is safe to reuse after `frame` returns. Only the
changed section is stored at each instant. A stable entity layout allows
the live renderer to project its previous corners. A new model or a
different section key starts without motion history. For a different
view, add [a track](../../docs/camera.md#camera-paths-and-live-playback) or
pass `--track path/to/track.txt`. A path uses absolute world coordinates,
so the lake and boat in your capture must be on that route.

For a small trial, add `--first-frame 30 --end-frame 36` to either rendering
command. The live renderer writes PNGs to the named directory. The offline
renderer writes to `spectralgi/renders/turn-pt` in the current working
directory. Use `--output full` when you need linear EXRs as well.
