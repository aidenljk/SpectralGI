# Renderer regression checks

The test runner uses synthetic geometry and the same Java, JNI and device code as a player build.
It never launches Minecraft. Run it from the repository root with a JDK that supports `--release 21`.
Use `local.properties` or `SPECTRALGI_JDK` and `SPECTRALGI_GXX` to select tools as described in
[`local.properties.example`](../local.properties.example). Rebuild the jar after changing the native code or
the device programs. Stale embedded DLLs are otherwise indistinguishable from a renderer regression.

```powershell
python tools/build.py
python tools/qa/validate.py native
python tools/qa/validate.py java
python tools/qa/validate.py gpu
```

- `native` compiles and runs the C++ numerical checks under [tests/native](../tests/native) with C++17
  and assertions enabled. It needs a compiler and the source tree only. Use `--jobs 4` for four concurrent
  builds.
- Run `python tools/qa/validate.py bridge` separately on Windows x64. It builds a small MinGW client
  with warnings as errors and loads the **trusted** jar's `ngxbridge.dll`. Pass `--jar` to select a
  build. The loader needs the installed driver's `nvcuda.dll`, with no CUDA toolkit, NVIDIA headers
  or JDK needed for this check. It tests table size, revision, all seven entries and rejection of
  mismatches without mutating caller storage. It creates no GPU context. This is separate from
  `all` so a local numerical check never loads a DLL and a jar without the optional bridge can
  still run the general suite. Use `gpu --dlss` to test reconstruction itself.
- `java` compiles the headless test programs against the jar and checks the capture format, packed geometry,
  material classification, graphics programs, distributed examples and hot reload. It needs no GPU.
- `gpu` runs the transport, native interface, query, material, lighting, weather and reconstruction checks one
  JVM at a time. The geometry lifetime case replaces sections before a batch
  completes and checks the hit IDs, colour and media after a rebase and reset.
  The diffuse case checks analytic samples through the extension ABI and
  reflected light through both cameras. Use a supported NVIDIA driver and RTX GPU. Some cases compare GPU results with the CPU
  renderer. The first run can take several minutes to compile the larger OptiX programs on a cold driver cache.
- `all` runs the three groups. Use `--dlss` to require active DLSS Ray Reconstruction and test the sky
  resolve and programmable post-processing on that path. Use `--all-modes` to add repeated module switches
  and the extended estimator comparisons. They include shifted MLT film borders and a bright room
  that forces photon map growth. These options apply to `gpu` or `all`.

The default output is a fresh temporary directory. `--output` chooses a new directory that must not exist.
Each case has its own working directory, generated captures, checkpoint files and a
`test.log` with the command line. On Windows the JVMs in a report share one
`native-cache` directory. The key covers all packaged DLLs, including optional
companions. Repeated runs verify file contents and repair truncated or changed entries.
The directory can be removed after all processes exit.

For multiple independent reports set `SPECTRALGI_NATIVE_CACHE` to the same **private**
scratch directory or pass `-Dspectralgi.nativeCache=...` to an individual JVM. A
configured cache retains each distinct set of DLLs and never prunes other builds.
Ordinary game installs keep using `.spectralgi/native` in the game directory.
The separate `-Dspectralgi.nativeDir` points directly to a Linux installation.

`report.json` records the jar hash, selected features, elapsed times and relative log paths. The runner
updates the report after each case and exits nonzero if any case fails. Java cases must exit successfully
and print a PASS line. Set `--jar` to test a specific build and repeat `--only` to select tests by name.

```powershell
python tools/qa/validate.py native --only manifold --only solar_windows
python tools/qa/validate.py gpu --only OpticsCheck --only ReflectedSunTest
python tools/qa/validate.py gpu --all-modes --only SpectralPackTest --only ModuleSwitchTest
python tools/qa/validate.py gpu --dlss --only PostPixelsTest
python tools/qa/validate.py gpu --only HeightFogTest --only TerminalSegmentTest
python tools/qa/validate.py gpu --only SkySamplingTest --only InternalSunTest --only LocalLightingTest
python tools/qa/validate.py native --only sky_sampling --only solar_windows
python tools/qa/validate.py native --only diffusion --only cloud_shadow
python tools/qa/validate.py gpu --only FoldedSunTest --only SlabTest --only EquiangularTest
```

The fog check compares first-hit distributions and shadow rays with an
independent optical-depth integral. The terminal-segment check integrates
isotropic single scattering in a sphere, compares a strict white furnace,
and checks straight transmission across two filters and a finite lamp
seen through fog. The lamp cases exercise each sampler in isolation.

The sky tests check integral mass, forward and reverse PDFs, the caps at
both poles, and a checkerboard with a million-to-one brightness ratio.
The internal sun test unfolds a glass or ice rib onto a planar reference.
The local light fixture compares four regions spanning a doorway with
independent direct lighting, continuation and transport settings.

For atmospheric reference runs, see the [daylight validation procedure](daylight.md).

## Warming the live programs

To exercise the live OptiX path on a new driver before opening a
world, run this in the repository with the same JDK, GPU, account,
jar and cache settings you will use in the game.

```powershell
$jar = 'build/libs/spectralgi-0.6.0.jar'
java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless warmup
java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless warmup --transport rgb
java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless warmup --pack examples/packs/polar-arc.sgi
```

Choose the command for the transport you use. A pack can require
spectral paths even if you ask for RGB. The spectral command includes
the optional transmission program when the renderer supports it. Use
`--dispersion off` to skip that preload. A completed command has
launched a 32 × 32 sky probe, consumed the pending live program results
and read back finite linear colour. The printed seconds include native
setup and that launch. No Minecraft install or capture is required.

The driver controls reuse across processes. A different pack stage
mask or the general programmable fallback can trigger another link.
This does not enable DLSS, exercise terrain, compile all offline
integrators or measure the speed of a game frame.

## Warming an offline shot

First choose the scene and integrator. Use the same driver, graphics
program and cache settings as the main render. From the repository on
Windows, for example,

```powershell
.\tools\qa\Warm-Photo.ps1 .\coast.sgscene -Verify
.\tools\qa\Warm-Photo.ps1 .\studio.sgscene -Integrator path -Frame 1920x1080
```

[Warm-Photo](../tools/qa/Warm-Photo.ps1) reads the captured camera and
executes one GPU image pass with the embedded graphics program. The
longer edge is 192 px. `-Frame` overrides the aspect ratio. Optional
`-Pack new.sgi` and `-Pack none` work like the photo command. Check
`render.txt` next to the tiny PNG under
`<Output>/spectralgi/renders/warm-<id>-1`. The default output root is
the working directory. Neither the input nor any driver cache is
cleared. The driver chooses which entries to retain.

`-Verify` runs a second probe in a fresh JVM and checks that the two
processes used the same graphics stages and estimator family. Each
elapsed time includes JVM startup, loading the scene, any program
compilation, sampling and file output. A previous run may already
have populated the cache. The probe uses a pinhole and one image pass.
Adaptive can also run several timing passes. A different lens, aspect
ratio, camera medium or view of the water and canopy can cause a
different program to load. A tiny render cannot predict full-size
memory use, time to convergence or frame rate.

## Replaying a capture

Supply `--scene` once per local `.sgscene` file. The camera test compares a dedicated 32-sample guide pass
against full path tracing with a nonzero film shift, a moving previous camera and two seeds. It checks
sample counts and verifies that a repeated guide pass leaves both the radiance and second moment intact.
The first capture is also used to check CPU and GPU EXR output, resume from an existing film, corruption
detection and switching devices while accumulating a photograph. Choose an ordinary capture with visible
lighting and the built-in path tracer for these tests. The input files are read-only.

`dev.spectralgi.FilmWalkTest` uses the first scene, first with independent paths and then with
BSDF branching, a lens and a custom sensor. It hashes all five raw film buffers under three tilings,
verifies every pixel weight and prints the hashes for paired comparisons across builds. To profile a
single whole pass size, use `-Dorder=0` with `-Dpasses=28` before the test class. The printed wall
and GPU times are per batch of `-Dbatch=1` samples by default.

```powershell
python tools/qa/validate.py gpu --only CameraGuidesTest --scene lake.sgscene --scene studio.sgscene
python tools/qa/validate.py gpu --only HeadlessFilmTest --only CheckpointDevicesTest --scene lake.sgscene
python tools/qa/validate.py gpu --only dev.spectralgi.FilmWalkTest --scene lake.sgscene
```

The assertions test correctness. Measurements in [transport validation](transport-validation.md) use
separate runs on an idle machine with reversed order, warm-up and paired seeds. Do not treat the wall time
in a regression report as renderer throughput. See [AGENTS.md](../AGENTS.md) for in-game capture precautions.

### Comparing reconstructed light

Use `preview <scene.sgscene> <new.png> --linear <new.exr>` to save
display-resolution RGB on the last frame. A scripted game capture with
`-Dspectralgi.qaLinear=true` also writes `<shot>-linear.exr` and logs
the number of active light faces. Both read the resolved image before
grading, bloom and the particle layer. They undo the exposure scale,
retain signed channels and use the same EXR scanline order as film.
The result still includes the input limits and temporal filtering of
the selected reconstruction path. To measure raw sample energy use
the separate `SPECTRALGI_READ_SAMPLE=1` diagnostic. Compare the same
light range, exposure, resolution, scene extent and camera history.
A small exported region can omit much of the in-game light table.

`dev.spectralgi.LiveTimingTest`, `DomeResolveTest` and
`PostPixelsTest` exercise the readback across reconstruction modes.
Use `--dlss` on a supported GPU to cover Ray Reconstruction.

## Geometry outside the view

Use a disposable copy of the QA `coast` world, with commands enabled, 10 chunks of render distance
and the default field of view. The shot list **edits blocks**, changes game rules, teleports and
freezes the server. Do not point `qaGame` at a regular game directory. Each invocation stages the
selected jar there. A repeated run id gets a new numbered folder. Use the path printed after `Saved`.

```powershell
& tools/qa/shots.ps1 -Runs glass -Shots shots-secondary-terrain.txt -Full -Width 1600 -Height 900
java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.6.0.jar tests/SecondaryTerrainTest.java build/qa/glass
```

The camera faces a freestanding glass slab. A red wall appears behind the camera, disappears and the
camera turns away and back. A 550 nm ray query compares the measured transmission aperture with
refraction through the slab. A ray-box intersection predicts the reflected wall and its distance. The
test excludes image filters and exposure from all geometry comparisons. A useful negative control is
`-JvmOption @('-Dspectralgi.secondaryTerrain=0')` on a fresh launch.

For the horizon test, add `-JvmOption @('-Dspectralgi.captureHorizon=true','-Dspectralgi.qaCaptureRadius=5')`
to a full run with `shots-horizon-detail.txt`. Run `tests/PhotoHorizonTest.java` with paths to
`lake.sgscene`, `loft.sgscene`, `high.sgscene` and `down.sgscene`. `tests/HorizonCaptureTest.java`
checks the last two for holes, duplicate tiles and orphaned canopy undersides. The capture radius
override applies to still images taken by this QA director. The normal F9 controls are unchanged.

To check a suspended deck, save the same camera twice with the simplified
horizon included. Put a one-block solid roof high above water. Use a disposable
world and a viewing direction through the gap. Check the captured geometry
for the actual underside and for vertical faces continuing into open air.
Keep the exact radius and camera fixed within each comparison. Also check
a call without horizon export, which excludes the simplified meshes.
The [tile test](../tests/terrain/HorizonTileTest.java) covers section edges
and water. Run `python tools/qa/archive/run.py` to check the compact and
read-only representation, including an unknown section under a high deck.

`python -B -m unittest discover -s tests -p 'test_*.py'` exercises dependency caching, interrupted
installs, same-version rollback and preservation of unrelated mods without a GPU or game.

### Keep constructed scenes out of the lake

`shots.ps1 -FreshWorld` makes a separate world in the configured QA
game for **each** run. Close the template first. The copy has a unique
`sgi-<run>-<suffix>` folder under `saves`. The script prints that name and
retains the copy for inspection. Allow space for each copy. Without this
option the script continues to use the named world directly.

```powershell
& tools/qa/shots.ps1 -World coast -FreshWorld -Runs boat -Shots shots-ripples.txt -Full -Width 1600 -Height 900
```

Use a clean lake as the template. An earlier diving camera saw a dark
shape above a boat. Tracing the refracted rays showed that the shape was
a previously constructed material platform about 81 m beyond the water
surface at Y=143–144. A camera looking down at the lake can also see
its shadow. Compare at least one submerged view looking upwards before
using the sequence as a visual reference.

## Measure a material without the game

The [material lab](../tools/materials/lab/README.md) links the same CPU scattering code
and uses the Java graphics pack compiler. It runs without a GPU or a scene. Use Windows x64,
a MinGW-w64 compiler and JDK 21 or later. Keep the lab outside the game instance.

```powershell
python tools/materials/lab/run.py --package build/lab --test
python tools/materials/lab/run.py --client build/lab examples/packs/temper.sgi
python tools/materials/lab/run.py --client build/lab --render examples/packs/brushed.sgi --material 234 --quality full
```

Click a sample for a 360–830 nm measurement. The probe uses 1 nm spacing in all modes.
The two PNGs use a simple display curve. Use `probe.csv` for the linear-light comparison.
A saved comparison folder as the argument to `--render` repeats both exposures into a
fresh directory and checks the PNG and spectral data. Control files apply to this
test fixture only. Use the tests below to include textures, geometry and weather.

## A greenhouse for material tests

Use the same disposable coast world. The generator builds a glass roof, two
reflecting channels, oak and spruce foliage, beds of flowers and a row of
lanterns. It overwrites a 26 × 20 × 25 block region and changes game rules.
The four finished views are `garden`, `flowers`, `dusk` and `night`. Keep the full
captures for identical geometry and lighting between experiments.

```powershell
python tools/qa/greenhouse.py build/greenhouse.txt
$shots = (Resolve-Path build/greenhouse.txt).Path
$jvm = @('-Dspectralgi.qaTime=31','-Dspectralgi.qaCaptureRadius=5','-Dspectralgi.dlssQuality=2','-Dspectralgi.spectralLive=true')
& tools/qa/shots.ps1 -Runs glasshouse -Shots $shots -Full -Width 1600 -Height 900 -JvmOption $jvm
java -cp build/libs/spectralgi-0.6.0.jar dev.spectralgi.Headless inspect build/qa/glasshouse/flowers.sgscene
```

`inspect` counts tagged quads, including geometry outside the image. A vanilla
capture at radius 5 gave 16 reference types, including 72 petunia and 24 pansy
quads. The numbers depend on chunk availability. Use the [light comparison](colour.md#two-white-lights)
to exercise the complete spectral path.

## Live program and queue changes

```powershell
python tools/qa/validate.py gpu --only LiveCompileTest --only TransmissionTest --only LiveSpectrumTest --only LiveSamplingTest
```

[LiveCompileTest](../tests/LiveCompileTest.java) polls two camera types and
both banks, renders a previous program while another is linking, checks
reference history, then closes during a link and creates a fresh renderer.
It prints the longest poll separately from total time. To test a cold cache,
set `OPTIX_CACHE_PATH` to a new empty directory for each process. Do not
remove the machine's normal driver cache. [TransmissionTest](../tests/TransmissionTest.java)
requires three runs with different queue capacities. The runner controls
the process environment, reference tape and telemetry assertions.

[LiveSamplingTest](../tests/LiveSamplingTest.java) resets the renderer for
each sampling mode. Two neutral plates exchange light under a finite lamp.
It tests the unfiltered per-frame mean and second moment over 320 frames.
The early modes must change individual samples, while reference, RGB and
a program with its own roulette rule must reproduce the control bytes.
For captured scenes, run `TransportVariance` with `-Dflags=1029`, `3077`
and `5125`. Keep bounce limits, camera and transmission settings fixed.

Pass `-Dfootprint=true` to check correlation across pixels in the raw
samples. Each `SPACE` line reports the variance of the sum in square
blocks of the chosen side, summed across blocks and divided by the
original pixel count. `powerY` uses luminance. `powerB` uses
`Y / (1 + gain × abs(Y))` with the fixed captured exposure (or one if
absent), reducing the influence of rare bright paths. A ratio compares
this quantity with its single-pixel value. In expectation, independent
pixels give one at every scale. A large ratio can also come from the
camera or shared light motion. Use paired scenes, the same frame seeds
and both powers. At 8 and 16 pixels, `HISTORY` repeats the power
measurement after exponential averaging (new weight 1/4 or 1/16).
Discard the first five periods and keep at least two observations.
These overlapping histories reveal changes that disjoint boxes can
miss when a sample sequence repeats. They model temporal persistence
on a fixed view. Measure DLSS and moving views separately. This extra
CPU work belongs outside timed tests.

For [an in-game capture](live-spectrum.md), compare `tests/TransportReplay.java`
in two separate JVMs. Set `SPECTRALGI_READ_SAMPLE=1` and
`SPECTRALGI_TRANSMISSION_SYNC=1` for both. Choose a fresh file, supply
`-Drecord=true`, then the source, capture path and output tape. On replay,
omit `-Drecord` and use the same two paths. The default comparison requires
zero RMS error. `-Dtolerance=0.001` allows a relative RMS
of 0.1% over the complete signed film. The weight of each sample must still
match and nonfinite values fail both runs. The optional `-Dpack=example.sgi`
overlays a program on the recorded camera. The default 24 frames at 256 by
160 take 15 MiB per control tape.

For performance, `-Dwall=true` on `tests/RtTime.java` reports the first, peak
subsequent, last and summed render call durations in milliseconds. Put JVM
options before the Java source. The GPU median and percentiles omit the
first third. When `SPECTRALGI_PROFILE=1` is set, the 120-frame summary
also splits `walk` into `walk.packet`, `walk.transmit` and `walk.reflect` on
frames with queued transmission. Do not add the parts to the total.

## Camera motion

`RtDlss` measures reconstruction after a warm-up. `-Dyaw=7.2` starts a turn
7.2 degrees from the recorded camera and ends at the recorded pose. The
test projects every second row and column of the current output into the
previous image, samples green bilinearly and excludes points outside the
overlap. It reports mean absolute difference, RMS and the worst frame,
all in 8-bit display units. Use `-DmaxAlignedMad=X` for an explicit gate.
This metric includes interpolation error, animated water, exposure changes
and shading noise. It cannot isolate ghosting by itself. Check the final
PNG next to a still capture and repeat the same setting.

```powershell
$opts = @('-Dframes=160','-Dmeasure=36','-Dwidth=1600','-Dheight=900','-Dgrid=320','-Dmode=3','-Dflags=911','-Dlook=true')
java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.6.0.jar @opts '-Dyaw=7.2' '-Dpng=turn.png' tests/RtDlss.java lake.sgscene
java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.6.0.jar @opts '-Dpng=still.png' tests/RtDlss.java lake.sgscene
java tests/ImageDiff.java still.png turn.png
```

`ImageDiff` measures per-channel bias, mean absolute error, root mean square error
and a signed luma grid (first minus second). For the same aspect ratio and integral
magnification, it box-averages the larger image. Pass `-DmaxMae=2` before the
source file for an explicit error budget. [Display comparisons](reconstruction.md)
include both stills and the eight-degree turn.

## Spectral reconstruction and movie I/O

```powershell
python tools/qa/validate.py java --only FilmFrameTest --only dev.spectralgi.FilmImageTest
python tools/qa/validate.py gpu --only dev.spectralgi.FilmImageTest
python tools/qa/validate.py gpu --dlss --only dev.spectralgi.FilmSpaceTest --only NativeLifetimeTest --only PostPixelsTest --only DomeResolveTest
python tools/qa/validate.py gpu --only TransmissionTest
```

The frame test round-trips old and extended AOV blocks, validates camera trailers
and checks that an interrupted replacement leaves the original film intact.
[FilmImageTest](../tests/FilmImageTest.java) covers the linear EXR reader.
The processing run exercises [development](reconstruction.md#develop-an-existing-film)
on shared native display code and checks the source films remain intact.
The GPU tests exercise signed detector responses in OIDN, OptiX temporal, 2x,
RR, point and stencil post-processing. Inputs include mixed gamut and in-gamut
controls, read-only guards, sensor programs and a nonzero buffer offset.

`TransmissionTest` runs three fresh JVMs and compares raw per-frame samples
in both shader banks. A zero MiB budget keeps every branch inline and turns off shader
execution reordering. One MiB forces overflow. The final pass has room for
every split. Telemetry is checked separately for a glass plate, a custom
wavelength and sensor program, and a six-metre pool over a diffuse floor.
The last scene exercises scattering, solar guiding and early roulette. The driver
waits for the optional module in this test only. To investigate a capture,
use the following two invocations in a scratch directory, with the same seed,
jar, camera and graphics program. `-Dpack=example.sgi` is optional on both.

```powershell
$env:SPECTRALGI_READ_SAMPLE="1"
$env:SPECTRALGI_TRANSMISSION_SYNC="1"
$env:SPECTRALGI_TRANSMISSION_LOG="1"
$env:SPECTRALGI_TRANSMISSION_MIB="0"
java --enable-native-access=ALL-UNNAMED -cp $jar '-Drecord=true' "$repo/tests/TransportReplay.java" $scene control.f32
$env:SPECTRALGI_TRANSMISSION_MIB="384"
java --enable-native-access=ALL-UNNAMED -cp $jar '-Dtolerance=.002' "$repo/tests/TransportReplay.java" $scene control.f32
Remove-Item Env:SPECTRALGI_READ_SAMPLE, Env:SPECTRALGI_TRANSMISSION_SYNC, Env:SPECTRALGI_TRANSMISSION_LOG, Env:SPECTRALGI_TRANSMISSION_MIB
```

The tolerance is an example for a captured scene with discontinuous visibility.
Inspect the error, total energy and final image. `RtTime -Dwall=true` (property
before the source file) also reports first render, slowest subsequent call and
its frame index. Keep compilation and steady-state times separate.

## Recording and shutter playback

Run the following from the checkout after building the jar. The runner compiles
the Java test set together because some fixtures are shared. To keep extraction
cost small across runs, set `SPECTRALGI_NATIVE_CACHE` to a private, writable
directory on a drive with space. The runner shares an extraction directory
between its own processes by default. Leave the variable unset for normal play.

```powershell
python tools/qa/validate.py java --only dev.spectralgi.OfflineDefaultsTest --only dev.spectralgi.FrameStreamTest --only dev.spectralgi.JobArchiveTest --only dev.spectralgi.RecordingWriterTest --only dev.spectralgi.CinemaLockTest
python tools/qa/validate.py java --only dev.spectralgi.CameraTrackTest --only dev.spectralgi.FrameMotionTest --only dev.spectralgi.ShutterFilmTest
python tools/qa/validate.py gpu --only dev.spectralgi.RecordingReplayTest --only dev.spectralgi.LiveTimingTest --only dev.spectralgi.ShutterRenderTest --only dev.spectralgi.CinemaIntegratorTest
```

- The stream test runs with a 32 MiB Java heap and a 12 MiB direct buffer
  limit. Archive, writer and index tests exercise interruption, lock ownership
  and recovery before publishing a replacement.
- The motion tests cover exact key times and interpolation between captures.
  Compare [shutter integration](camera.md) to the corresponding independent
  exposures **in linear radiance**. Use matching shutter centres, offsets
  and seeds. The CPU and GPU checks use the same moving light experiment.
- The cinema integrator test exercises the Java extension path, including a
  stopped pass. An unfinished frame must not advance the resumable take.
  The live timing test checks that saving the timing rows does not change
  playback. See [timing a moving camera](live-spectrum.md#headless-timing)
  for an A B B A comparison and its limits.
- In a disposable client, pass `-Dspectralgi.qaMovieScreen=true` to a
  PromoQa shot. This opens the actual offline options and uses its buttons
  to select PNG, a 180-degree shutter, temporal sampling, interpolation and
  the movie denoiser. Inspect `<shot>-movie.png` at the test window size.
  Repeat in both locales and check that changing an option near the bottom
  of the list leaves the edited row in view.

## Archived terrain, atmosphere and water

The archive reader can be exercised without launching a client. It uses the same Minecraft
and mapping dependencies as the mod build. Use a copy of a region directory, with the game
closed for the optional checksum comparison. The default run creates its own fixtures.

```powershell
python tools/qa/archive/run.py
python tools/qa/archive/run.py --region 'D:/sgi-check/coast/region' --minimum 3000
```

For in-game comparisons, use the disposable Overworld above. Keep the time override,
resolution, lens, terrain settings, exposure and camera constant. The lists below freeze
ticks and restore time 3400 and normal ticking on the final shot. If a run is interrupted
before the last shot, restore the QA world from the disposable copy.

```powershell
$opts = @('-Dspectralgi.qaTime=31','-Dspectralgi.storedTerrain=true',
          '-Dspectralgi.captureHorizon=true','-Dspectralgi.qaCaptureRadius=5')
& tools/qa/shots.ps1 -Runs coast -Shots shots-landscape.txt -Full -Width 1600 -Height 900 -JvmOption $opts
java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.6.0.jar '-Dtrace=true' tests/LandscapeCaptureTest.java build/qa/coast/high.sgscene build/qa/coast/day.sgscene
& tools/qa/shots.ps1 -Runs waves -Shots shots-wave-field.txt -Full -Width 1600 -Height 900 -JvmOption $opts
& tools/qa/shots.ps1 -Runs trains -Shots shots-wave-field.txt -Full -Width 1600 -Height 900 -JvmOption ($opts + '-Dspectralgi.waveSpectrum=false')
```

The terrain test checks disjoint cell footprints, waterlines and up to two detached
roofs per cell. Each roof needs a separate underside above the previous top. With
`-Dtrace=true`, downward queries check every top to within 0.002 blocks. For a
covered surface the query starts in the air gap directly above it. Counts depend
on the available terrain. Wind model checks, the numerical reference and the
difference between mesh and optical detail are in [water](water.md). See
[transport validation](transport-validation.md) for the direct and photon light tests.

## Independent light-sampling comparisons

Use an idle GPU and a new output path for each run. Avoid unrelated
JVMs, renders and encodes. The script checks for these processes on
Windows. Scene paths in these examples point to your own captures.

```powershell
python tools/bench/packets.py --test lamps --runs 6 --ms 1000 --shared-scale --out $study $cellar $harbour
python tools/bench/packets.py --test equiangular --runs 6 --ms 1000 --shared-scale --out $fogStudy --fog-density .08 --fog-height 162.5 --fog-falloff 5 --fog-g .5 $cellar
```

The first experiment toggles `SPECTRALGI_LIGHT_PROBES`, the second
`SPECTRALGI_EQUI`. Use PT, branched PT or the camera tiles of Adaptive.
A pack with a `lights` stage owns the lamp mixture. A well-lit room
with multiple local sources is a useful control. For the second
experiment the first camera segment should pass through scattering
water or fog. Height fog defaults to zero density. Its base defaults
to the eye height in the capture.

A finite `FogVolume` also works for the second comparison. Bake one
between a side lamp and the camera, or use a smoke plume in a captured
room. Check for a change in linear radiance when the lamp is removed,
then compare the lit means across modes. `SPECTRALGI_EQUI=0` turns off
the extra distance sample. With `1` the camera bypasses the pilot and
with `2` (default) it can skip that sample in sunlit water or isolated
sunlit mist when the nearby lighting table shows little lamp power.
Use a separate JVM for each setting.

A/B use matching seeds. B/A use a second, independent seed range.
The GPU timer counts the complete batches through the budget.
`--samples` in place of `--ms` compares fixed work. Each run also
reports frame luminance, its standard error across independent seeds,
the brightest pixel mean and mean per-pixel variance in linear light.
The program records both orders and SHA-256 digests of the JAR and
each input scene in `summary.json`.

With `--shared-scale`, both arms of a pair use the **other** pair's
average luminance at each pixel, floored at 5% of that pair's frame
mean. This avoids letting a bright outlier in a test image set its
own denominator. `sharedY` divides the sample variance by the square
of this scale. `sharedRGB` does the same for the mean of the three
channel variances. `sharedGap` is the absolute difference in luminance
between adjacent independent films divided by the scale, averaged over
pixels and disjoint film pairs. An odd last film still contributes to
the means and variances. This last metric emphasizes typical noise.
Use all metrics together and compare the means separately. Agreement
between noisy estimators alone cannot establish physical accuracy.

The shared calculation streams four numbers per pixel per arm. At
320 × 180 the four temporary files together occupy about 7 MiB per
scene. They are discarded after the summary is written.

### Comparing two builds

Keep the scene files, camera settings and GPU fixed. Use a new output
directory and run the two jars in both orders. The second pair gets new
seeds. The command below tests a thin lens with a seven-blade aperture.

```powershell
python tools/bench/packets.py --jar $base --candidate $candidate --out $study --samples 32 --runs 8 --width 256 --height 144 --filter-radius 1.5 --water-dispersion off --lens 1.85 1 65 7 17 .8 --shared-scale $arch $macro
```

Omit `--lens` for the pinhole. The filter defaults to a half-pixel box
in this benchmark. The in-game photo default is a 1.5-pixel truncated
Gaussian. Check the two reported orders, including timing and luminance
differences. `--candidate` cannot be combined with `--test`.

## Shader pack playback

After a development build, run `python tools/qa/post.py --modern` to exercise the game's
post-processing in hidden GLFW windows. This separate check needs the development
instance library cache, the intermediary client jar and an OpenGL driver. It loads
the built mod without launching Minecraft. Omit `--modern` for the 3.3 case alone.

The fixture installs non-default pixel buffers, offsets, indexed colour masks and
blend equations, texture bindings and samplers. It checks the caller's state after
normal draws, pack replacement, a missing depth plane and an invalid transfer.
Synthetic first-hit distances and weather uniforms check orientation, depth and time.
A generated composite reads level two from colortex3 and writes colortex0 without
a final pass. Its second draw checks for stale mip levels and lunar state. A deliberately
unlinked two-target writer and an incompatible cube sampler must be excluded. The
Java group's `PostChainTest` compares 16,384 selections against forward execution
with both depth choices, both clearing policies and random persistent buffers.
A queue worker submits a draw to the context owner while the original look is pinned.
Replacing the pack on disk and changing the live amount must leave the worker's PNG
unchanged. The GPU group's `CinemaIntegratorTest` separately checks that a failed
draw publishes no AOV or receipt, that a changed look invalidates a resume, and
that damage to a requested post image reopens just that frame.

For the end-to-end Windows check, supply a recording with `base.sgscene`
and valid timing, and a **new** output path. The script launches the
development client at the title screen with a temporary local profile.
It never opens a world. It leaves the profile, logs and output images at
the requested path for inspection. Add `--sodium path/to/sodium.jar` to
load Sodium in that profile as well.

```powershell
python tools/qa/post.py --modern --recording recording --output build/qa/post-title
```

The queue loads a named test pack on a photo, disables it on another,
handles a missing pack and resolves the live selection on a short movie.
For each case the test checks the saved job status, reported look,
presence of styled PNGs and the movie plane mask.

## Rain, glass and the camera shutter

```powershell
python tools/qa/validate.py all --only lens --only streak_window --only rain_glass --only wave_frame --only dev.spectralgi.FrameMotionTest --only dev.spectralgi.WeatherTrackTest --only dev.spectralgi.ShutterFilmTest --only PrecipitationTest --only RainLightingTest --only PaneRainTest
```

Use [the cabin list](../tools/qa/shots/shots-rain-glass.txt) with the
`-FreshWorld` switch on a closed copy of the coast QA world. Keep
`-Dspectralgi.windHeading=180` and `-Dspectralgi.qaTime=31` fixed. Capture
both sides of the pane with `-Full`. Re-render a single saved `.sgscene`
to compare `glass_water=0`, the default and
[window runoff](../examples/packs/window-runoff.sgi). The cutout frame
and the lamp reflections should survive a change to the bead field.

The numerical detector fixture uses 480 × 270 pixels. A vertical flag
1 mm from the aperture should cut about half of the weather opacity on
**both** sides of the image. Compare a seven-blade pupil with the same
pupil rotated through one sector and with an independent ray scene.
The clock test places nine successive 1/512 s strata near the end of a
simulated day. Compare their average to the full 9/512 s analytic streak.
The positive control incorrectly uses a full streak at every stratum.
The two images need not agree exactly. Projected visibility and the
conversion of optical depth to alpha do not commute with averaging.

From a scratch directory a single case can be launched by passing
`-DshutterOnly=true`, `-DwindowsOnly=true` or `-DlensOnly=true` before
`PrecipitationTest.java`. The regular suite also exercises the live
display and the saved photo layer.

## Biome transitions during a storm

```text
python tools/qa/validate.py all --only dev.spectralgi.ClimateWindowTest --only precipitation_field --only GraphicsProgramTest --only PrecipitationTest --only PaneRainTest --only WetSurfaceTest
```

Use `tools/qa/shots/shots-snowline.txt` on a disposable copy of the coast QA
world. It edits blocks and biome data. The capture driver clears the weather
before every shot, so each wet shot requests rain explicitly. At the pier look
east from the centre line. Check for snow on the left and rain on the right
of the *same* frame. Move the eye into either biome and check the other
side still falls. Finally replace the right-hand biome with desert. Keep
the left-hand flakes while the right half loses drops and water impacts.

The synthetic tests compare the sum of optical depths to separate masks,
check movement of the floating origin, validate 12 packed phase labels per
float and exercise a maximum-length graphics program after the map. A wind
track preserves a captured map. An explicit precipitation track overrides it.

## Turns and stationary lights

`LightGridUpdateTest` checks the light table revision and active face
count following a series of edits. For a separate visual diagnostic,
compile `tests/LiveStability.java` against the mod and run
`LiveStability <capture.sgscene>` with both on the class path. The
default is DLSS Quality at 960 × 540. JVM settings `-Dmode=-1`,
`-Dwidth=1280` or `-Dframes=144` select OptiX, a different display
width or the number of measured frames per motion phase. For a live
RGB water comparison at the same settings as `StageScan`, supply
`-Dflags=783 -Dbounces=5 -Dgrid=320 -Dmode=0 -Dwidth=1920`. Require
`DLSS true` for a DLSS measurement. The `Fixed` rows track variance
over the full stationary interval in log brightness (stops squared)
per pixel and per 16 × 16 block average. Partial border blocks receive
weight proportional to area. This also catches slow variations that
barely register in a first difference. Optionally use
`-DmeanFile=still.f32` to save the per-pixel stationary mean in stops,
little-endian float32, bottom row first. Choose a new path. Compare
edge contrast there at the same exposure. The log includes a .02
floor and is averaged after taking the log. Add `-Dseries=true` to collect
a `DELTA` row for each comparison (frame, phase, valid samples, mean
absolute difference, RMS, jumps, bright jumps). `-DchangeFile=power.f32`
writes the stationary mean squared first difference at **every** pixel
in the same layout as the mean file. The summary differences and
`DELTA` use a two-pixel stride and crop two pixels around the edge.

The test locks exposure at the recorded value and discards 96 frames.
It then compares each reconstructed view with the previous one while
holding still and while turning about the lens. Turning comparisons
reproject a world direction into the previous camera. Reported changes
are absolute differences in log2 of display-scaled linear luminance
plus 0.02. Jumps exceed one stop. Bright jumps have at least one
endpoint above one in these units before taking the log. The metric
includes interpolation, scene motion and disocclusions at image edges.
Check brightness and detail separately. Removing useful signal also
makes frames appear more stable.

### Measuring geometry edits

Run `LightGridUpdateTest <capture.sgscene>` with
`SPECTRALGI_READ_SAMPLE=1` and `SPECTRALGI_TRANSMISSION_SYNC=1` set in
the test process. The default 240 frames replace one non-emissive
secondary-ray quad per frame in a fixed section. To vary the length set
`-Dframes=N`. The probe checks that its section is vacant before use.
It does not change the capture on disk. Compare p50 and p95 between
warmed runs with identical cameras, light counts and options.
The signature covers samples from two raw channels at a stride of 17,
so equal signatures provide a spot check on these channels.

## Terraced rain courtyard

The native `rain_storage` check runs without a GPU. It checks exact
mass before quantization, rotation symmetry, an isolated basin, tall
drops, water, missing columns, interpolation, rebasing and material
gating. Test the packaged kernel separately with NumPy and the CUDA
driver. The Python solver scatters in double precision along undirected
edges, independently of the tiled gather in the kernel.

```powershell
python tests/reference/rain_storage.py build/libs/spectralgi-0.6.0.jar
python tools/qa/courtyard.py "$env:TEMP/courtyard.txt"
```

Use the shot list with `tools/qa/shots.ps1 -FreshWorld` on a disposable
copy of the coastal test world. It replaces terrain, biome data and
game rules in the copy. Set `-Dspectralgi.wetSurfaces=true` and
`-Dspectralgi.qaLinear=true` for a scene-linear image before the
precipitation overlay. The first view loads the terrain. Compare the
polished andesite between raised slabs, the rim of the pond and the
sheltered paving in `court` and `lip`. The last pose, `after`, clears
the sky but retains the decaying water film. For an A/B comparison,
replay the same saved scene in both builds. Independently launched games
can have different exposure histories and particle times.

### Adaptive film and tile lifetime

The GPU test `dev.spectralgi.AdaptiveLifecycleTest` creates a small lake,
checks both raw film counters and the per-channel second moments, and switches
between cold, warm, resumed and resized frames. A 17 × 17 frame and a 32 × 32
frame share a 2 × 2 tile grid but differ in pixel capacity. The runner checks
the forced three-sample tile map and odd reconnection folds. Run the numerical
checks `adaptive_dispatch` and `adaptive_moments` without the game or CUDA.

Use an independent pair of random seed ranges to compare images before
denoising. In mode 7, `--image-iterations` counts only estimates accumulated
in the film. GPU timing still includes all measuring iterations. Each arm
reports the average number of calls (`it`), image contributions (`images`),
the fraction of absolute luminance variance in the ten highest-variance
pixels (`top10Y`) and the 99.9th percentile of per-pixel luminance variance
(`p999Y`). The metrics keep all samples. Inspect each scene and pair, since
one direct caustic can dominate the average of a small film.

```powershell
python tools/bench/packets.py lake.sgscene --jar A.jar --candidate B.jar --mode 7 --adaptive merged --image-iterations 32 --runs 8 --shared-scale --out work/lake-pair
```

For isolated estimator tests, `--adaptive pt` disables photon merging,
`pt-merged` keeps the caustic estimators, and `--tile-samples 1..8` fixes
the number of PT samples for either. `bpt` and `vcm` force bidirectional
tiles. The automatic policies are `unbiased` and `merged`. Use
`--test water-beam` with a submerged camera, one jar and a merging policy to
compare the straight camera beam against separate point estimates.

### First use of Adaptive

`dev.spectralgi.AdaptiveStartupTest` requests Film, VCM, Adaptive and Reconnect
together, reads the linear film and repeats the request on the same handle.
Use the runner's `gpu --only dev.spectralgi.AdaptiveStartupTest` selection.
`tests/native/compile_budget.cpp` covers task selection without a driver.

For cold measurements use a fresh process and a separate writable
[`OPTIX_CACHE_PATH`](https://raytracing-docs.nvidia.com/optix8/guide/optix_guide.241022.A4.pdf#page=23)
per trial. Record the first begin time, second begin time, output sum
and peak process memory. Set `SPECTRALGI_COMPILER_JOBS=1` for serial
linking or `2` to explicitly allow two jobs on a sufficiently large
machine. These values control independent program families. The
[OptiX task API](https://raytracing-docs.nvidia.com/optix8/api/optix__host_8h.html)
still distributes work within each family. With the variable unset, Windows
checks logical core count, available RAM and commit headroom. Hosts without
a memory query default to serial links. `SPECTRALGI_OPTIX_LOG=3` also
prints when two jobs were selected. Restore the environment after testing.
Never empty the player's driver cache for a benchmark.

### Water segments and primary glints

The `water_segment` native test enumerates camera, surface, volume and
reconnection cases. It also integrates a nonuniform attenuated signal
over sampled cylinders and over the full interval, including short
segments. The GPU test `dev.spectralgi.CameraGlintTest` aims the same
camera straight at the zenith and down into a flat pool. Every pixel in
the crop should see the solar disc at normal incidence. The ratio of
the two linear films should approach the water Fresnel reflectance,
including when transmitted wavelengths reconnect at the floor.

For real scenes, use one jar and each of the following in turn.
Keep the other switches and seeds fixed between arms.

```powershell
python tools/bench/packets.py ocean.sgscene dive.sgscene --test secondary-beam --mode 7 --adaptive pt-merged --tile-samples 2 --water-dispersion off --image-iterations 20 --runs 8 --shared-scale --out work/segments
python tools/bench/packets.py wake.sgscene --test glints --mode 7 --adaptive pt-merged --tile-samples 2 --water-dispersion on --image-iterations 20 --runs 8 --shared-scale --out work/glints
```

`SPECTRALGI_PTC_OFF` bit 32 keeps point gathering on secondary water
segments. Bit 64 disables the Adaptive camera split for reflections
aimed into the sun or moon. Bit 16 still controls the separate direct
underwater camera estimator. The numerical and synthetic GPU tests do not require a
Minecraft installation or a world save.

## Optical snow on a receiver

```
python tools/qa/validate.py all --only snow --only graphics_fold --only dev.spectralgi.SnowCoatingTest --only dev.spectralgi.FogVolumeTest --only GraphicsProgramTest --only dev.spectralgi.FrameMotionTest --only WetSurfaceTest --only SnowSurfaceTest --only leaf --only LeafOpticsTest --only SnowQueryTest
```

The host probe compares the finite layer with the composition of a
free slab and an opaque reflector. Include both zero absorption and a
black backing. The camera tests traverse the sixteen weather layouts in
both directions and place a graphics pack immediately after each one.
The maximum archive includes all 128 local volumes, the full precipitation
field, height fog and surface snow. A replay mixes two layers of equal
optical area but unequal mass, then removes one entirely.

The neutral court in `SnowSurfaceTest` has wet surfaces disabled. It
isolates the effect of fine and coarse grains. The same world in warm and
dry cells should match the bare receiver. Repeat under a raised roof.
A program that suppresses the snow must also recover the bare receiver.
The CPU and GPU comparison uses an illuminated open surface.

`SnowQueryTest` checks an opaque neutral surface at 470, 620, 700 and
810 nm. It independently composes the reflectance and transmittance
of a free slab with an uncoated target. It then reverses transmission
through a plain and a measured leaf, checking the actual BSDF, the two
reported fluxes and the reverse density. The host leaf test sweeps
all 190 transmitting LabPBR codes. The snow test integrates pairs of
samples across the edge of an overhang at several wind headings.

For a visual check on a disposable save put a roof over half a timber
deck. Fix the shutter, exposure, lighting, and view. Compare
`set snowCoating off`, `set snowCoating .1,90`,
`set snowCoating 1.2,80` and `set snowCoating 1.2,440` in four film
shots. Look for powder outside the roof line, clear wood underneath
and more visible fibres as the layer thins. Secondary light from snow
can brighten nearby walls even when they have no snow on them.

## Underwater air

Build the mod and run the analytic and renderer checks with

```powershell
python tools/qa/validate.py all --all-modes --only bubbles --only bubble_transport --only entrainment --only WaterPhaseTest --only BubbleTest --only BubbleLightingTest --only BubbleLiveTest --only dev.spectralgi.WeatherTrackTest --only dev.spectralgi.FogVolumeTest --only dev.spectralgi.FrameMotionTest
```

The runner supplies raw live readback for BubbleLiveTest only within
its process. See [transport validation](transport-validation.md#scattering-below-waterfalls-and-boats)
for the reference integrals. A general submerged view does not guarantee
a bubble source. Use an exposed fall into a pool, or record a moving
boat with water interactions enabled. In a film script, use
`set bubbles 1,0` for the fall, `set bubbles 0,1` for the hull or
`set bubbles off` to clear both. For a cloud of known size, use
`set bubbleVolumes 4,61,9,1,.6,1,.8` in water near (4,61,9).

Look across the flow with the camera one or two blocks below the
waterline. Direct sunlight from behind the camera helps distinguish
the plume from a rock wall. Save a snapshot with `at 1 snapshot plunge 5`.
Compare the **same** snapshot with `--bubbles 0,0` and `--bubbles 1,0`.
Separate live takes differ in wave time, boat motion, exposure history
and the state of the denoiser. Use them to inspect movement. Use the
fixed scene for measurements.

## Loaded blocks and subsurface profiles

```powershell
python tools/qa/validate.py all --all-modes --only diffusion --only mist --only MaterialMapTest --only MineralLightTest --only SubsurfaceTest --only dev.spectralgi.FrameBlocksTest --only BubbleColumnsTest --only dev.spectralgi.FilmScriptTest
```

With an isolated client world, put a horizontal band of quartz next
to honeycomb and calcite. Install [Mineral Light](../examples/mineral-light/MineralLight.java).
Place a black overhang four blocks above half the band. Try
`time 6000` and `set suntilt 0` with the eye between the band and
the overhang. Freeze a snapshot and compare `--subsurface 0` with
`--subsurface 1`. Check the colour gradient across the shadow, the
boundary between the materials, and the low-weight calcite texels.

For [Bubble Columns](../examples/bubble-columns/BubbleColumns.java)
place two four-block columns in source water on soul sand and magma.
Use `at 1 find minecraft:bubble_column 24`. Check the count after
the update ticks, snapshot the pond, replace both bases with sand and
repeat. Keep automatic entrainment off for the comparison. A provider
should preserve any pre-existing authored volumes.

### Signed patch measurements

Run `tests/PacketBench.java` with `-Dsubsurface=0` and then `-Dsubsurface=1`.
Both it and `tests/LiveNoise.java` preserve the recorded mixture when this
option is absent. For a 576 × 324 raw film, the following command measures
two patches either side of the horizontal centre in the middle material.

```powershell
java --enable-native-access=ALL-UNNAMED -cp $jar "-Dw=576" "-Dh=324" "-Druns=8" "-Dspp=32" "-Dsubsurface=1" "-Dpatches=274,136,10,52|292,136,10,52" "$repo/tests/PacketBench.java" $scene
```

Use `x,y,width,height` in the raw buffer, starting at zero. Each `PATCH`
row gives the signed linear RGB mean and a standard error per channel.
The sampling units are independent renders of the patch. Correlations
within a frame can be large, especially with a shared photon pass.
Retain the same camera, resolution, pass budget, run count and starting
seed across treatments.

### Pausing one still

A standalone renderer may use `RenderQueue.renderPhoto(job, pause)`. Its
`BooleanSupplier` is consulted between image passes. A single true result
requests a pause. A call stopped before the first complete pass produces
no empty image. For resumable integrators, call again with the same scene,
settings and job ID to continue. Keep a separate signal for each caller.
Changing the queue stop flag has no effect on a standalone photo.

```powershell
java --enable-native-access=ALL-UNNAMED -cp $jar "$repo/tests/CheckpointDevicesTest.java" $scene
java --enable-native-access=ALL-UNNAMED -cp $jar "-Dscene=$scene" "-Dmode=VCM" "-Dsamples=39" "$repo/tests/CheckpointTest.java"
```

Run from a new scratch directory. The first test changes devices between
pauses. The second pauses at one third and two thirds of the image budget,
then checks that completing the job removes the recovery file.

For a separate JVM, add `--pause-file <path>` to `Headless photo`.
An existing file prevents the first pass. Creating it during rendering
requests a pause at the next complete pass. The process prints
`[SpectralGI] photo paused` with the take name and sample count. A zero
count means there is no new image to resume. A positive count comes
with a checkpoint and a partial image. A failed checkpoint write fails
the command. To continue, clear the pause signal and supply the original
options, a new name and `--resume-from <old-output>/checkpoint.bin`.
The requested sample count is the total budget including restored passes.
SPPM and MLT do not have resumable state.

### Relighting a capture

Use `--sky 3.5 --sun 3,4,0,.85,0` for a physical sky, turbidity
3.5, a world-space direction towards the sun and a daylight multiplier
of 0.85. The fifth component sets moon intensity. The direction is
normalised. For the lunar disc use `--moon-phase 0` (full), 1–7 in
Minecraft order or -1 (uniform disc). `--sky off` turns off the physical
sky. Set `--night 1,0` for star strength 1 and no built-in aurora.
Both gains range from 0 to 8. Use `--stellar-sky on` to select the
catalogue, or `off` for the procedural star field. The catalogue
requires an active physical sky and a dark enough sun angle. A
[weather track](camera.md#weather-tracks) overrides the groups it names.

For a [new viewpoint](camera.md#reframing-one-capture), copy the numbers
on the `Camera key` line from `inspect` to a poses file, adjust the key
and pass `--track poses.txt --at 0`. A simultaneous weather track uses
the same time. In a stills plan use `"track": "poses.txt", "at": 0`.

`--aerial`, `--convection`, `--wet-surfaces`, `--rough-diffuse`,
`--rough-glass` and `--natural-water` take `on` or `off`. The default
keeps each captured setting. A pack can supply its own sky or material
response. Include the same pack and scene edits when continuing a film.

For both `photo` and `cinema`, `--dispersion` controls solids and
`--water-dispersion` controls water independently. Both take `on` or
`off`. Water dispersion is off by default. `--volumes` selects medium
transport. Use `--filter-radius 0.5` for a box filter or a value above
0.5 through 2.5 for the Gaussian reconstruction radius in pixels.
For `path` and `branched`, `--light-samples 1..16` selects samples per
direct-light estimate. `--manifold on` requests the analytic refracted
sun proposal. A displaced surface still uses regular path sampling.

For `photo`, `--exposure` accepts `captured` (the default) or an
absolute display multiplier in (0, 4096]. This value goes into
`render.txt`. It can change across a resume without changing the
linear EXR. To develop a retained film again, keep the sample budget
at the saved count and supply a new output name.

### Inspect a detail at final resolution

To choose the number of samples, test a small window containing a
difficult material or a bright, out-of-focus light. In the same
working directory as the photo command, use a fresh output folder.

```powershell
java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless detail $scene window --size 3840x2160 --crop 232,427,320,192 --samples 512 --milestones 32,128 --integrator path --seed 714
```

- `--size` is the full frame. The four crop integers give the zero-based
  left and top edges, width and height in pixels. Keep the camera track,
  media, pack, seed, integrator and lens identical to those of the photo.
- This writes the results for 32 and 128 samples under `spp-32` and
  `spp-128`. The final sample count goes directly in `window`.
  Give strictly increasing milestones below the final count. All of
  these images share the same growing film.
- `beauty.exr` has the original linear RGB values. `stderr.exr` estimates
  the standard error per channel from the two sample moments beginning
  at sample two. The estimates can miss rare paths. A small value does
  not bound bias or guarantee convergence. Compare independent seeds
  as well, especially for caustics. The error metrics in `render.txt`
  use the crop's own brightness distribution. Check `error_pixels` and
  `error_invalid_pixels` for coverage. At one sample, with missing or
  invalid moments, or without a positive mean luminance, the receipt
  reports `error_estimates=unavailable` and omits the four numbers.
- `preview.png` uses a simple display curve and the requested exposure.
  Compare the raw EXR for exact pixels. This mode skips denoising, bloom,
  detector precipitation and display extensions.
- Only GPU `path` and `branched` are supported. A crop saves path
  launches and readback. The GPU still allocates a full film. It needs
  the original detector coordinates for projection, filter jitter,
  sun coverage and random numbers. Paths can leave the window.
  The default is 128 samples with `path`.
- `HeadlessFilmTest` compares every channel of two crops with the
  corresponding pixels in a full photo at two sample counts, including
  a crop that reaches both high edges of the bottom-up device film.

### A series of stills

The [serial runner](../tools/stills.py) starts a fresh Java process for
each take. It needs Python 3.10 or later, a built jar, Java 21 or later
and one or more scene captures. Save a file such as `album.json` next
to the captures. Relative input paths are resolved from the plan.
An optional `java` entry specifies an executable in place of the one
on PATH. Use JSON strings for on/off switches.

```json
{
  "version": 1,
  "jar": "spectralgi.jar",
  "reserveGiB": 12,
  "defaults": {
    "size": "3840x2160", "samples": 512, "integrator": "path",
    "seed": 38, "denoiser": "oidn", "output": "full"
  },
  "shots": [
    {"name": "dawn", "scene": "lake.sgscene"},
    {"name": "interior", "scene": "timber.sgscene", "options": {"samples": 1024}}
  ]
}
```

```powershell
python tools/stills.py album.json check
python tools/stills.py album.json run
# From another terminal
python tools/stills.py album.json status
python tools/stills.py album.json pause
# After the first runner returns
python tools/stills.py album.json resume
```

To free the terminal, append `--background` to `run` or `resume`.
The launcher prints the PID and a fresh log path in `logs` next to the
plan. It gives the runner its own input and output streams. A launcher
exit confirms process creation only. Check `status` and the log. This
process requires the computer to remain awake and your login session to
stay active. A reboot, job manager or sign-out can end the process.
Afterwards, use `resume` with the original plan.

For an optional local contact sheet, add `"gallery": "en"` or
`"gallery": "zh"` at the top level of the plan before the first run.
Each shot can include a plain text `title` and `caption`. Keep
`stills_gallery.py` next to `stills.py` when copying the renderer.
Open `album-output/index.html` locally. Only complete takes with a
valid report get download links. During a long PNG or full render,
refresh the page to see a small camera preview. The initial render
and the shader compile can take a while. Once progress reports start,
the image normally changes about every 30 seconds. A short take may
finish before the first image. The page uses relative paths and
requires no web server. A locked HTML or preview file does not
interrupt the queue.

The runner sets `-Dspectralgi.stillPreview=true` on these gallery
jobs. A standalone `Headless photo` accepts the same JVM property.
The renderer reuses a progress readback, samples the entire film
in linear light, applies the camera display transform and replaces
one `preview.png` per take. It fits inside 480 × 270. After publishing
the report the renderer removes its temporary preview if possible. Denoising,
precipitation and a separate GLSL pass are absent from this preview.
A render without a gallery or a request for EXR alone does not
produce a preview by default.

- `check` reads the plan and hashes its inputs without creating output or
  starting Java. Rendering still validates the individual photo options.
- `status` checks published files again. A missing image, a truncated
  retained checkpoint or an unexpected layer size gives `incomplete`.
  Recent receipts list byte counts. For a legacy report, only availability
  and nonzero length can be verified. The checkpoint reader checks the
  compressed contents and scene identity upon resume.
  For an active take the command estimates remaining
  tracing time after two reports spanning at least ten seconds. It uses
  the last six reports at most. Denoising, file export and later shots
  are excluded. Adaptive allocation and competing applications can
  change the rate.
- `run` respects an existing pause request. `resume` clears it. Both
  take an exclusive lock and skip completed images after checking the
  report, dimensions, budget and required film files. A changed plan,
  capture, camera or weather track, pack or jar needs a new plan name.
- The runner checks available space before every take. It adds an
  allowance for the larger of the two publication peaks (replacing a checkpoint or writing the output layers) to
  `reserveGiB`. `check` shows the allowance for each shot. For native
  3840 × 2160 with `full`, it is about 1.4 GiB. Leave room in the reserve
  for driver and library caches and any writes by other programs. This
  check does not preallocate disk blocks.
- New `render.txt` files include the source and camera fingerprint in
  `scene_key`, estimator revision, camera pose (when representable),
  celestial inputs and a byte count per image and guide. `graphics_stages`
  lists the effective embedded stages after overlays. For a nonempty
  program, `graphics_sha256` covers the encoded program only (big-endian
  binary32 words). A change in exposure leaves that key alone. An embedded
  `post` stage affects the main PNG. The separate `png_shader_pack` field
  describes the optional GLSL pass that writes a second PNG. The runner
  checks each published size, including optional depth and stellar guides,
  before skipping a shot. Size checks catch truncation. They do not
  detect replacement by a different file of the same size.
- For a single accumulated film, `error_pixels` gives the number
  of pixels with a valid mean and at least two second-moment samples
  over the total. Group counts can differ from primary sample weights.
  `error_invalid_pixels` counts malformed statistics. An incomplete
  film or a nonpositive mean luminance reports `error_estimates=unavailable`.
  The display and error-based stop both wait for complete estimates.
  [FilmStatisticsTest](../tests/FilmStatisticsTest.java) checks all
  four metrics and grouped moments.

- Look under `album-output/spectralgi/renders/<name>-001/` and
  `album-output/logs/`. A restart picks the last available checkpoint,
  passes it to the renderer for validation and writes to a fresh take.
  With no saved passes, the new take starts from zero. A failed JVM
  stops the queue. A prior take and its images remain available.
- `queue.json` records completed transitions. For progress during a take,
  `status` reads the latest renderer message, normally printed every
  30 seconds. The initial shader compilation can take several minutes.
  Use `pause` for a controlled stop. Closing a terminal or interrupting
  a render may lose the passes since its previous five-minute save.
  The JVM locks `renderer.lock` separately, so a surviving renderer can
  finish publishing even if the runner exits. Request a pause, let the
  JVM exit and run `resume` to pick up the last complete checkpoint or
  skip an image that was already published. Leave the lock files in place.

### Reconstruction lifetime

`python tools/qa/validate.py gpu --dlss --only RrIsolationTest` needs a
Ray Reconstruction capable driver. It opens a warm-coloured live camera
and a blue cinema frame in the same process. The two use identical sizes.
The test closes and reopens the cinema renderer, disables and reconfigures
the live renderer, then overlaps both calls on different threads. It also
checks that a live shutdown leaves the cinema session available.

### Paired live timing

On a machine with a JDK (21 or newer), NumPy, Pillow, nvidia-smi and the
normal game driver, close other GPU workloads. Use a new output folder.
For example, from the source tree, with two unmodified captures shared by
both builds, run

```powershell
python -B tools/bench/paired_live.py `
    --baseline C:\bench\before.jar --candidate C:\bench\after.jar `
    --out C:\bench\live-01 --frames 240 --size 1920x1080 `
    --cases full,glide C:\bench\shelf.sgscene C:\bench\pier.sgscene
```

Each fresh JVM replays the same settings. A1 and B1 follow the command-line
order. B2 and A2 reverse the order of the captures. `full` advances simulation
time at 60 Hz with the camera fixed. `glide` adds a ±6° pan and ±12 cm of
travel over 240 calls. Choose captures where the camera stays in the same
medium. Use `static` to freeze the clock. Keep sunlight, weather, resolution,
depth, water grid, reconstruction mode and the active resource pack fixed.

- `inputs.json` identifies the GPU, resolution and SHA-256 of each build and
  capture. Each arm keeps its own log and a CSV of GPU and wall times for
  every draw. The first third of the calls warm up history. The proof PNG
  reads the last frame after timing.
- `summary.csv` gives the median of the two per-run p50s, p90s and other
  reported percentiles. Negative changes mean shorter times. Inspect both
  paired percentages, the two wall-clock medians and the tail. If they tell
  different stories, repeat the experiment and check for throttling.
- Absolute errors are in display code values (0–255). Compare A to B alongside
  A to A and B to B, especially with stochastic sampling or reconstruction.
  Judge bias against a separately rendered linear reference. This test covers
  the live renderer after scene upload. Run a game capture to investigate
  chunk decoding, residency changes, memory pressure or overall game FPS.

Use `--cases balanced,balanced+glide,fast,spectral` for a second series.
These select the three spectral walk budgets. In this tool `full` refers
to the default RGB feature set, while `spectral` means the full continuous
walk. The prepared programs include the optional single-wavelength
transmission program. Its compilation is recorded in preparation time.
Queue capacity still follows observed demand. Frame flags in the CSV are
the incoming masks. In `live::canonicalFlags` a spectral walk clears RGB
photons, cache and temporal reservoir bits. A custom roulette stage can
also override the selected walk, so avoid it when comparing budgets.

### Memory used by shared triangles

For a controlled comparison use `--compare-panels` with the **same** jar
on both sides. Give each PBR capture a distinct file name for the CSV.
For example, rename copies of two pool captures taken with different
texture sizes. Keep the original snapshots.

```powershell
python -B tools/bench/paired_live.py --baseline $jar --candidate $jar --compare-panels --out panel-test --frames 258 --cases full pool128.sgscene pool1024.sgscene
```

The A arms disable the panel instance builder. The B arms allow up to
262,144 instances, the normal limit. This isolates the native geometry
builder after the game captured the faces. Opposite-winding removal in
the section writer is common to both sides. Each arm has an
`allocations.log` stream with `SPECTRALGI_GAS_LOG` and
`SPECTRALGI_MATERIAL_LOG`. Use the last complete build in each scene
after deferred compaction. The checker requires one PBR upload per scene
and matching counts on both B arms. `memory.csv` lists these bytes.

* `geometry_bytes` sums descriptors, instance acceleration, opacity
  arrays, packed quads and triangle acceleration. The count omits water
  animation buffers, temporary storage, renderer state and the driver.
* `maps` counts the two uploaded material planes. `dense` gives their
  size as ordinary RGBA arrays. The colour atlas is separate.
* `instances` counts translations. `faces` counts quads in the original
  sections that are now in shared models. `models` counts the distinct
  accelerated shapes, including differences in UVs or materials.

Inspect these separately from frame time. A reduction in triangle
storage can leave the time of a walk essentially unchanged.

### Block models in the live and photo passes

Use a new disposable copy of the development coast world. The scripts change
blocks at (1065, 146, 824), time, weather, gamerules and player mode. Start
with the stock textures, settings and no extensions. Put the build under
test in that copy's mods folder. To compare Sodium, repeat in another copy.

```powershell
$control = Join-Path $copy 'control'
python tools/qa/cabinet.py $control
$opts = @("-Dspectralgi.film=$control", "-Dspectralgi.filmFps=24")
& tools/instance/Launch.ps1 -World coast -GameDirectory $copy -JvmOption $opts -Width 1440 -Height 810
```

Once `stores: done` appears in `control/film.log`, create an empty file
`control/quit` from a second shell to close the disposable client. With
the JDK in PATH, check the captures without a GPU.

```powershell
$jar = (Resolve-Path build/libs/spectralgi-0.6.0.jar).Path
javac --release 21 -cp $jar -d build/capture-check tests/ModelCaptureTest.java
java -cp "build/capture-check;$jar" dev.spectralgi.ModelCaptureTest $control
```

The check distinguishes terrain UVs on the bell from extra texture rows on
the other models. It checks saved material words, exact geometry at three
positions in a travelling shot and draw suppression on the live client.
The sign and banner should stay visible in the live PNGs. The last shot
changes the live cap from 128 to 16, 0 and back to 128 while the snapshot
retains all 300 boxes. Check the two views side by side in
`control/out/sprites` and `control/out/furniture`.

### Turning in a room with a full texture pool

Use a **disposable QA instance** of 1.21.1 with the coast QA world
closed. The [shot list](../tools/qa/shots/shots-detail-turn.txt)
clears blocks inside (940,148,828) to (968,162,856), places a floor
and walls and changes the weather, gamerules and player position.
Set `SPECTRALGI_QAGAME` to the isolated game directory. Use PowerShell 7,
JDK 21 or newer and Python with NumPy and Pillow. Generate the pack
once, then enable only this pack over vanilla and close the client.

```powershell
$pack = Join-Path $env:SPECTRALGI_QAGAME 'resourcepacks/Copperleaf-3001024.zip'
python tools/qa/copperleaf.py $pack --size 1024 --count 300
```

Use the default field of view, no extensions and no other pack.
The 4096-wide stitch leaves room for four 1024 px tiles in a 48 MiB
detail pool. The walls use eight different 1024 px textures.
Each settled view includes two of them in front of the camera.

```powershell
$jar = (Resolve-Path build/libs/spectralgi-0.6.0.jar).Path
$out = (New-Item -ItemType Directory build/detail-turn).FullName
$opts = @('-Dspectralgi.detailLog=true', '-Dspectralgi.detailPoolMiB=48',
          '-Dspectralgi.qaCaptureRadius=3', '-Dspectralgi.detailTimings=true')
javac --release 21 -proc:none -encoding UTF-8 -cp $jar -d $out tools/qa/CheckDetail.java tools/qa/DetailTurn.java
foreach ($id in @('distance', 'view')) {
    $argsView = $opts + "-Dspectralgi.detailView=$($id -eq 'view')"
    & tools/qa/shots.ps1 -Jar $jar -World coast -FreshWorld -Full -Shots shots-detail-turn.txt `
        -Out $out -Runs $id -Width 1600 -Height 900 -JvmOption $argsView
    $mode = @()
    if ($id -eq 'distance') { $mode = @('--observe') }
    java -Xmx1536m -XX:MaxDirectMemorySize=2500m -cp "$out;$jar" dev.spectralgi.DetailTurn `
        "$out/$id" $pack "--live=$out/$id.log" @mode
    if ($LASTEXITCODE) { throw "Detail check failed for $id" }
}
```

The live check follows publication messages until each screenshot. It
also checks for unnecessary uploads on the two-degree turn. The still
check independently locates all 216 inward faces in each capture.
For every full tile they use, it compares all three planes to the
source at every texel, accounting for the LabPBR specular conversion.
With view preference enabled all 54 front-facing squares should have
their original 1024 px material in each view. The distance-only control
reports misses without failing on the selection. Incorrect texels,
missing geometry or invalid UV footprints fail in either mode.

### Cutout coverage, depth and a live block edit

Use the same 300-texture pack and isolated game as the turn test,
with a 70° field of view, Fancy graphics, two mip levels, render
distance 9 and simulation distance 5. These shots also replace blocks
in the garden volume, clear parts of the wall, change the weather and
replace a plant with a solid cube. Work on fresh copies of a disposable
world. Leave the camera and lighting controls unchanged between runs.

```powershell
$jar = (Resolve-Path build/libs/spectralgi-0.6.0.jar).Path
$out = (New-Item -ItemType Directory build/detail-depth).FullName
foreach ($id in @('off', 'on')) {
    $vm = @('-Dspectralgi.detailPoolMiB=48', '-Dspectralgi.qaDepth=true', '-Dspectralgi.qaLinear=true',
            '-Dspectralgi.qaCaptureRadius=3', '-Dspectralgi.dlssQuality=0', '-Dspectralgi.bounces=5',
            '-Dspectralgi.maxWidth=1280', '-Dspectralgi.neuralCache=false', "-Dspectralgi.detailDepth=$($id -eq 'on')")
    & tools/qa/shots.ps1 -Jar $jar -World coast -FreshWorld -Full -Shots shots-detail-depth.txt `
        -Out $out -Runs "edge-$id" -Width 1600 -Height 900 -JvmOption $vm
}
javac -encoding UTF-8 -proc:none --release 21 -cp $jar -d $out tools/qa/DetailDepthCheck.java
java -Xmx256m -cp "$out;$jar" dev.spectralgi.DetailDepthCheck "$out/edge-off" "$out/edge-on"
```

Use the same lighting preset for both launches. A run ID beginning with
`off` also disables the lighting look in `shots.ps1`. The `edge-` prefix
keeps that setting fixed. Enable both depth and linear EXR capture.

The test reads the camera from every snapshot before comparing pixels.
Leave the camera alone during capture. If a rotation or translation
changes, discard that pair and repeat the capture. Horizontal coordinates
in the diagnostic are relative to floating 1024-block origins. A small
turn can tilt the wall by several millimetres within the central crop.

The optional depth EXR carries raster view distance, traced view distance
and coverage in R, G and B. A missing surface has zero distance. This
file is diagnostic data. Do not develop it as colour. The check looks
for fragments where a visibly blue-green background was obscured by
green foreground in a full-coverage depth disagreement. There must be
enough disagreements to exercise the old failure and at least a 95%
reduction in the residual pixels, both against a wall and through an
opening. The central 99 × 99 pixels of the opaque views must agree in
both depth planes to within 0.001 blocks. The two launches have separate
temporal histories. Their total number of candidate pixels can differ.

### Material graph baking

Compile the microbenchmark once against the current API, then change
only the runtime jar. Use two builds of the graph API and the same
version of Celadon. Run on an otherwise idle machine.

```powershell
$out = (New-Item -ItemType Directory build/bake-time).FullName
javac --release 21 -encoding UTF-8 -proc:none -cp $candidate -d $out examples/celadon/Celadon.java tools/bench/MaterialTime.java
$i = 0
foreach ($version in $baseline,$candidate,$candidate,$baseline) {
    java -Xmx64m -cp "$out;$version" MaterialTime | Set-Content "$out/$i.csv"
    if ($LASTEXITCODE) { throw 'Bake benchmark failed' }
    $i++
}
```

Each case uses a 1024 × 1024 sprite, six warmups and nine timed bakes.
Compare the means of the paired medians. The second and eighth order
statistics indicate spread within a process. Check both CRC32C columns
first. A protected plane keeps the contents of the previous case.
`axes24` applies 24 chained sine operations on each axis. `mix24` feeds
similar patterns to per-texel expressions using two colour channels.
Long chains stress the column cache. The shorter patterns and the
Celadon controls matter for typical packs. Keep this CPU result separate
from pack loading, streaming, texture fetches and GPU frame times.

### Single-frame material declarations and animated grids

Follow the isolated QA setup above with a fresh copy of the coast test
world. Enable only the generated pack above vanilla. The treatment of
the two kinds of 1024 × 1024 file must differ even though their PNG
headers match. The fan and two metals each have one frame. Diamond
blocks play sixteen 256 × 256 frames in a square sheet.

```powershell
$pack = Join-Path $env:SPECTRALGI_QAGAME 'resourcepacks/FernFrames.zip'
python -B tools/qa/copperleaf.py $pack --size 1024 --count 11 --metadata
# Enable FernFrames.zip in the QA profile before running the commands below.
$jar = (Resolve-Path build/libs/spectralgi-0.6.0.jar).Path
$out = (New-Item -ItemType Directory build/detail-frames).FullName
$opts = @('-Dspectralgi.detailPoolMiB=96','-Dspectralgi.detailLog=true','-Dspectralgi.qaCaptureRadius=3')
javac --release 21 -proc:none -encoding UTF-8 -cp $jar -d $out tools/qa/CheckAnimation.java tools/qa/CheckDetail.java
& tools/qa/shots.ps1 -Jar $jar -World coast -FreshWorld -Full -Shots shots-detail-frames.txt `
    -Out $out -Runs frames -Width 1600 -Height 900 -JvmOption $opts
$films = (Get-ChildItem "$out/frames" -Filter '*.sgscene' | Where-Object Name -NotLike 'arrival*').FullName
java -Xmx2g -cp "$out;$jar" dev.spectralgi.CheckAnimation @films
if ($LASTEXITCODE) { throw 'Animated grid failed' }
java -Xmx2g -cp "$out;$jar" dev.spectralgi.CheckDetail "$out/frames/leaves.sgscene" $pack 1056 1024 `
    fern:block/fronds/fan minecraft:block/copper_block minecraft:block/gold_block minecraft:block/iron_block `
    minecraft:block/oxidized_copper minecraft:block/polished_deepslate minecraft:block/stone
if ($LASTEXITCODE) { throw 'Full detail failed' }
```

The clock is live. Check for at least two distinct frames with exact
pixels and UVs. If the atlas has a different base height, use the row
reported by `Captured ... full-size block sprites` for the leaves shot.
The static planes are tested against the original pack.

The optional `--frame-size 1024` changes the diamond sheet to
4096 × 4096. Use a new pack, capture directory and run name, then pass
`-DframePixels=1024` to `CheckAnimation`. A successful frame check
covers 1,048,576 pixels and verifies actual geometry mapped into the
frame. The static detail shelf can coexist with this ordinary animation.
The pack still needs memory for Minecraft to hold its animation sheet.

### Cost of updating animated blocks

[AtlasTime](../tools/bench/AtlasTime.java) alternates two RGBA buffers
on each of up to eight visible squares. A floor uses the entire 4096 × 2048
block atlas, with 1536 extra rows and a live detail pool. Each timed
iteration includes the updates, a 32 × 32 render and a blocking linear
readback. Compare the same JVM options on the same hardware in both
orders. Atlas generation, initial upload, 20 warmup frames per row and
verification of captured bytes are outside each timing interval.

```powershell
$jar = (Resolve-Path build/libs/spectralgi-0.6.0.jar).Path
javac --release 21 -encoding UTF-8 -proc:none -cp $jar -d build/atlas-time tools/bench/AtlasTime.java
java --enable-native-access=ALL-UNNAMED -cp "build/atlas-time;$jar" dev.spectralgi.AtlasTime
java --enable-native-access=ALL-UNNAMED -Dpadded=true -cp "build/atlas-time;$jar" dev.spectralgi.AtlasTime
java --enable-native-access=ALL-UNNAMED -Ddirect=true -cp "build/atlas-time;$jar" dev.spectralgi.AtlasTime
```

The padded run leaves 128 extra pixels on each source row. The direct
run uses a plain atlas without the detail pool. Leave
`SPECTRALGI_TEXTURE_STREAM` unset. Use `-Dsubmit=true` only with
`-Ddirect=true` to time the host calls without the render. Use
`-Dold=true` for an older build that supports detail rows but only
accepts tightly packed regions. These synthetic measurements isolate
transfer and synchronization costs. For game-frame tests, use the
same saved view with the animated resource pack installed.

### Selecting camera paths for a still

Use a dry canopy capture and a build with both options. For an
independent water comparison, replace `--a-no-canopy` with
`--a-no-water` and give the two arms the same water capture.

```powershell
python -B tools/bench/adaptive.py shade.sgscene --baseline $jar --candidate $jar `
    --a-no-canopy --out build/compare-canopy --reference 1024 --ms 12000
```

Check the plan in every log. If the shot fails the coverage tests the
two arms may select the same estimator. The four trials in each arm use
paired seeds, an A–B–B–A order and equal warm time per seed. A separate
four-seed path reference estimates film error. Compare the variance,
average error and first-iteration cost independently. The reference
still has sampling noise. Inspect the pilot time and the full film
before choosing a method on a difficult caustic.

To see the exact films scored above, use the same capture and film
dimensions with a current jar. Each output needs a new directory.
The Java launcher develops every seed and a `mean.png` in each group.

```powershell
$dir = "build/compare-canopy"
$tool = "tools/bench/DevelopTrials.java"
java --enable-native-access=ALL-UNNAMED -cp $jar $tool shade.sgscene 480 270 "$dir/newA" `
    "$dir/0-A/4093.rgba" "$dir/0-A/7.rgba" "$dir/3-A/42.rgba" "$dir/3-A/1009.rgba"
java --enable-native-access=ALL-UNNAMED -cp $jar $tool shade.sgscene 480 270 "$dir/newB" `
    "$dir/1-B/4093.rgba" "$dir/1-B/7.rgba" "$dir/2-B/42.rgba" "$dir/2-B/1009.rgba"
java --enable-native-access=ALL-UNNAMED -cp $jar $tool shade.sgscene 480 270 "$dir/newRef" `
    "$dir/reference/6629.rgba" "$dir/reference/9287.rgba" "$dir/reference/10091.rgba" "$dir/reference/14293.rgba"
```

Keep the floating-point films for numerical comparisons. Each trial is
normalized by its own uniform sample weight, then given equal weight in
a signed linear mean. All previews use the exposure saved in the scene
and the same display transform, without denoising. The reference uses
independent seeds. Compare its mean against the other means to look
for large shifts, and compare matching A and B trials to inspect noise
in a single time budget.

### Reference accumulation in a running client

On a fresh disposable coast copy, use the cabinet setup above with
a fresh control directory. Keep the default scale (0.8), maximum width
(1280) and reference setting (off). The arguments below replace the
cabinet staging and launch commands.

```powershell
python tools/qa/cabinet.py $control --reference
$opts = @("-Dspectralgi.film=$control", "-Dspectralgi.filmFps=24")
& tools/instance/Launch.ps1 -World coast -GameDirectory $copy -JvmOption $opts -Width 1280 -Height 720
```

The first take runs `tick freeze` after the room setup. The integrated
server still accepts commands and the client keeps tracing. `restore`
runs `tick unfreeze`. If the session is interrupted before this point,
unfreeze the disposable world manually before using it for other tests.
The renderer does not stop world ticks during normal reference use.
Create `control/quit` after the third take (`restore`) finishes.

Run `python tools/qa/cabinet.py $control --check-reference` against
the completed folder. The first two shots should stay at 1024 × 576
with a single history restart on frame 96. They change gain on frames
24 and 72, EV on 48 and ambient light on 96. The third shot should
return to live reconstruction with no reference samples. The check
expects a static scene. If a frame fails, compare its resolution,
transport and sample count with the previous row and check the log
for terrain updates or an extension changing the light. Add
`-Dspectralgi.secondaryLog=true` to see off-camera section submissions.
A submission alone does not establish a geometry change. Identical
uploads are filtered by the native renderer.

Repeat with a new control folder and `--edits` on both commands to
exercise real terrain changes. Use the same launch command as above.

```powershell
python tools/qa/cabinet.py $control --reference --edits
# Launch, let all three takes finish, create control/quit and wait for exit.
python tools/qa/cabinet.py $control --check-reference --edits
```

Both reference takes set an air block to air on frame 12. History must
survive. They place a sea lantern on frame 36 and remove it on frame 60.
The spectral take edits a cell in front of the camera, RGB a cell behind
it. The server, chunk builder and rendering thread run asynchronously.
Expect one restart in each interval [36, 48) and [60, 72), before the
next display adjustment. The deliberate ambient change on frame 96
remains mandatory. Checks on all other frames stay the same. Verify the
command and section logs for any unexpected resets.

### Game memory with high-resolution block materials

Use an isolated, closed QA instance with one Copperleaf pack enabled. Generate it outside the working profile with `python -B tools/qa/copperleaf.py path/to/Copperleaf.zip --size 1024 --count 40`. Install and enable that ZIP in the QA instance. Record the pack hash. The first ten sets provide the active test materials. Remaining sets simulate resource reload pressure from materials outside the view. Count alone says little about the number of active tiles.

```powershell
$opts = @('-Dspectralgi.qaCaptureRadius=3','-Dspectralgi.dlssQuality=0',
    '-Dspectralgi.bounces=5','-Dspectralgi.maxWidth=1280','-Dspectralgi.neuralCache=false')
$env:SPECTRALGI_MATERIAL_LOG = '1'
.\tools\qa\shots.ps1 -Runs @('profileB1') -Shots shots-copperleaf.txt -World coast -FreshWorld -Width 1600 -Height 900 -JvmOption $opts
```

The shot list places a pool and a material wall in a temporary world copy.
Keep the camera still during capture. Check that all four frames were
saved and read the block atlas dimensions and material residency lines.
The log distinguishes active page allocations, source bytes and the
capacity of the high-resolution region. Each describes a different
part of the allocation.

Compare two configurations in A, B, B, A order using a fresh JVM,
a fresh world copy and a new run ID each time. Warm the driver cache
for **both** binaries before drawing a steady-state conclusion.
For a same-build comparison add `-Dspectralgi.detailPoolMiB=0` to A
for 40 sets or `-Dspectralgi.detailPoolMiB=48` for 300 sets. Use the
default budget in B. A 300-set pack can exceed the base atlas limits
with high-resolution streaming disabled.

Track Java process peak working set separately from sampled private
commit and whole-device memory. A 250 ms CPU sampling interval and
roughly one device sample per second are sufficient for the baseline
here. Keep the full trace and the interval from the first saved frame
to the last. The printed GPU time at each camera is a single frame.
For frame timing use the headless replay suite.

### Track the game's GPU allocation on Windows

The device total includes applications running outside the game.
Start the JVM in a private instance and follow the same process ID
through all four captures. For a Windows driver with WDDM counters,
read the following properties about once per second. Record the
actual timestamp after each query as well as its latency.

```powershell
$memory = Get-CimInstance Win32_PerfRawData_GPUPerformanceCounters_GPUProcessMemory -Filter "Name LIKE 'pid_$($gamePid)_luid%'"
$memory | Select-Object Name, DedicatedUsage, SharedUsage, LocalUsage, NonLocalUsage, TotalCommitted
```

Use the JVM process ID for `$gamePid`. Confirm the adapter LUID
and physical device index used by CUDA. On a hybrid laptop, another
row can belong to the integrated GPU. Read dedicated and shared
usage separately, in bytes. The local, non-local and committed
counters describe overlapping allocations. Sampled peaks can miss
short spikes. Report the longest interval between readings and keep
the process peak working set, private commit and board usage in
separate columns.

For the in-world median use the interval starting one second after
the first screenshot timestamp and ending before the last one.
The game log gives time to the nearest whole second. For each
metric average the two A values and the two B values separately,
then compute the percentage change from A to B. Inspect both pairs,
including a run that goes against the average.
