# Interactive spectral transport

F7, More, Weather and water offers the **continuous wavelength** preview.
The default is still RGB. A pack that needs spectral quantities selects the
wavelength walk automatically. The same stage mask is used in headless
replay. The preview evaluates the offline path tracer's interfaces, spectra
and media, with one camera sample per pixel and frame. It has a separate
bounce budget and a compact branch stack. The neural cache, real-time
reservoirs and RGB photon splats do not provide wavelength-dependent path
weights and stay off in this mode. Reference accumulation retains signed RGB.
See [reconstruction](reconstruction.md) for the signal passed to DLSS.

## Path sampling

The terrain page offers three budgets for real-time wavelength transport.
**Full** starts path roulette at depth three. **Balanced**, the in-game
default for spectral preview, tests at the first two events as well, using
the square root of the regular survival probability. **Fast** uses the
regular probability at those events. Direct lighting at a vertex is
evaluated before this decision. The weight of a continuing path divides
by its survival probability. All three use the same four wavelengths,
solar guiding and bounce limit. Dim indirect paths are noisier when
terminated early. A live bounce limit still truncates transport.

The spectral camera groups its 24-bit wavelength samples in time.
An [offline table builder](../tools/spectrum/pair.py) measures how each
group of tickets responds to a white spectrum, broad colour gradients
and narrow bands. It pairs groups with complementary RGB errors, then
repeats the process for the averages. The table is a permutation of
4096 indices. A pixel-specific scramble preserves aligned groups of 2,
4, 8 and larger powers of two. The remaining digits select the exact
ticket and the leading wavelength. This keeps the original probabilities,
including when a pack supplies a custom proposal. The grouping is tuned
to the default observer and proposal.

The first direct-light choice, BSDF coordinates and first dielectric
choice use separate scrambled Sobol coordinates. Queued transmission,
the reflected packet and inline fallback identify the sample by its
camera pixel and frame. Later decisions continue on the path's random
stream. A fast-moving camera and a rare, bright path can both reduce
the benefit of grouping. Photo and cinema estimators have separate
schedules.

On the first submerged surface the brightness carried to the vertex can be
small even when the next ray can reach the sun through a wave. With solar
proposal fraction *r* and ordinary survival *p*, the probability of continuing
is *q = r + (1 − r)p*. Among survivors, the probability of a solar proposal
is *min(0.84, r/q)*. The cap reserves at least 16% of proposals for other
directions. The estimator uses the actual mixed density and compensates for
survival once. Camera rays through a cave or overhang still test visibility.
The offline walk and the full budget keep their original schedules.

```powershell
java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.6.0.jar dev.spectralgi.Headless preview harbour.sgscene test.png --transport spectral --sampling balanced --frames 180 --dlss quality
```

Without either option a preview uses RGB. `--transport spectral` alone
selects full spectral transport. Specifying `--sampling` alone now selects
spectral transport for **all** three budgets, including `full`. For older
commands that supply both `--transport rgb` and `--sampling full`, the explicit
RGB selection wins. A pack can still require spectral transport.

Use `--bounces 5 --dispersion on` to match a five-bounce game shot. The
accepted range is 1 to 12, with a default of 12. Dispersion defaults to on.
`--dispersion off` disables directional wavelength splitting in transmissive
materials while retaining spectral transport when selected. The preview
log reports the transport mask, bounce count and dispersion before frame one.
Java callers can add
`NativeBridge.SPECTRAL_BALANCED` or `NativeBridge.SPECTRAL_FAST` to
`NativeBridge.SPECTRAL_WALK`. A custom `roulette` stage, reference
accumulation and RGB ignore both bits before testing history. No photo
or cinema settings change.

## Loading the right programs

The first live camera chooses the transport bank after the graphics program
has been evaluated. A dedicated camera module supplies depth, motion, path
starts and denoiser guides to either spectral bank. It can omit the RGB walks,
photons and reservoir passes. The module archive still accepts older bundles
that supplied camera programs in a full live module.

The Fabric client polls `NativeBridge.prepareLive(flags, program)` on the
render thread. Minecraft can render while the driver compiles. Each bank
owns its job. A pack switch can request another program while a previous
one is still compiling. The jobs read an immutable archive and link OptiX
handles with the CUDA context current on the worker. The render thread
uploads the shader binding table and selects the program for the verified
camera. Only a completed composite suppresses vanilla entities. Closing
joins outstanding work and releases unpublished groups before destroying
the OptiX context.

A synchronous client can omit the poll. Direct render calls wait for the
requested program. Use `-Dspectralgi.syncCompile=true` to exercise this
path in the game. Even a warm cache can need a short setup period for
native loading, scene uploads, DLSS and acceleration structures.

## Smooth transmission

[The primary walk](../native/spectral_live.cu) counts complete four-way
dispersive splits at the eye. A queued split keeps the origin, the two
active media, the four transmitted directions, the parent queue index
and the common random seed in 96 bytes. Four scalar threads trace the
transmitted siblings. Each writes signed radiance and its final seed into
its own slot. A final packet pass traces the reflection and adds the
siblings in the same order as the inline stack. No floating point atomics
combine the four signals.

The rotation in the 24-bit wavelength variate is reversed to recover
stack order. This preserves the sub-bin variate for a custom wavelength
proposal. Each scalar sample carries one quarter of the parent estimator
weight. The final transmitted seed restarts the common reflection. The
first pass keeps partial total internal reflection, incomplete splits and
overflow on the inline stack. The queue does not prune dim wavelengths,
reduce the bounce limit or approximate dispersion.

The demand counter travels with exposure telemetry. The first frame uses
the inline path. When more than one pixel in forty needs a full split,
the driver starts compiling the scalar program in the background. The
count from a completed frame, with 25% headroom and rounding to 2048
entries, controls the optional allocation. It reuses spare storage behind
the required path starts. Under memory pressure the renderer tries smaller
capacities, delays further growth and keeps the inline path functional.
A quick camera turn changes scheduling, never the number of siblings.

| Diagnostic setting | Meaning |
| --- | --- |
| `SPECTRALGI_TRANSMISSION_MIB=384` | Default limit on optional packet storage. Zero forces the inline path. |
| `SPECTRALGI_TRANSMISSION_SYNC=1` | Block on first demand, useful for deterministic scheduling in comparisons. |
| `SPECTRALGI_TRANSMISSION_LOG=1` | Report the completed frame index, demand and capacity. |
| `SPECTRALGI_OPTIX_LOG=4` | Driver diagnostics including compilation times and live state. |

All are process environment variables. Leave the last three unset for play.
These options have no effect on the offline integrators.

### Warming the transmission program

For a timed recording, poll `NativeBridge.prepareLive(flags, program, true)`
from the render thread. This includes the optional scalar transmission
program when dispersion and the full camera split are active. The two-argument
overload keeps ordinary play demand-driven. A camera and packet can start
together. After the camera finishes, the optional program may overlap the
packet link when CPU and memory headroom allow. The hint never installs a
program or allocates a per-pixel queue. On a failed optional link the
ordinary inline path remains available.

Directed shots and spectral headless runs with `--warmup` request this
preparation automatically. The first completed frames still measure how
much transmission storage the view needs. Keep at least a few warmup
draws when comparing steady frame times.

For a direct timing run use `-DpreloadTransmission=true` with
[RtTime](../tests/RtTime.java). This includes the scalar program in
the preparation poll, before the measured frames. The ordinary
`-Dprepare=true` poll can finish earlier. A cold run can then spend
the whole measurement in the inline path. Keep the same policy for
both builds and check the separate preparation time in the log.

## Replaying the game display

Use a new in-game snapshot and try the following commands. Keep
resolution, denoiser, transport and bounce settings matched to the shot.

```powershell
$jar = 'build/libs/spectralgi-0.6.0.jar'
$main = 'dev.spectralgi.Headless'
$opts = @('--size','1600x900','--dlss','quality','--sampling','full','--bounces','5','--warmup','24','--frames','48')
java -cp $jar $main inspect boat.sgscene
java --enable-native-access=ALL-UNNAMED -cp $jar $main preview boat.sgscene game.png @opts --look captured
java --enable-native-access=ALL-UNNAMED -cp $jar $main preview boat.sgscene clear.png @opts --look captured --fog 0
```

- A normal preview uses the default bloom and night strengths. `--look off`
  disables those and highlight roll-off. A separate pack can still edit the output.
- `--look captured` restores the recorded bloom, night strength, daylight
  curve and terrain fog. It also sets `--exposure captured` unless a gain
  is specified explicitly. `--fog captured` selects just the saved fog, while
  a numeric override selects a synthetic distance (zero disables the fade).
  Both captured options require a scene containing the display record.
- The daylight curve acts on premultiplied display bytes. It has no effect
  on the meter or linear reconstruction. Terrain fog can enter the reconstruction
  itself. The offline photo and cinema integrators ignore the live display record.
- A sequence keeps the base settings. Each frame checks its own camera medium
  after displaced waves and boat interiors. If the camera is underwater, the
  water path supplies the scattering and both the terrain fade and daylight
  curve switch off. A snapshot made underwater has neither effect to restore
  when the camera resurfaces.
- A fresh history, different
  loaded chunks, raster layers, game post effects and a moving camera can all
  affect a comparison. Use the game director to record the final composite.

## Headless timing

A playback rate selects the **times to render**. Measure actual work with
`--output timings`. This skips display readback and PNG compression.
It still runs the same path tracer, denoiser, exposure and display pipeline.
For controlled comparisons, `--exposure captured` holds the base scene's recorded
multiplier across the entire preview or sequence, including warmup. A positive
multiplier up to 4096 fixes a different gain. `--exposure auto` turns the meter
back on and respects the camera's EV compensation. Omit the switch to keep the
scene or recording's own policy. Check the `exposure` column of the timing CSV.
Choose `--output both` for the matching images. A `sequence` writes
`timings.csv` and copies any active tracks to a fresh directory. A frozen
`preview` writes directly to the requested CSV path, or adds `.csv` to
the PNG path when saving both.

```powershell
$jar = 'build/libs/spectralgi-0.6.0.jar'
$main = 'dev.spectralgi.Headless'
java --enable-native-access=ALL-UNNAMED -cp $jar $main sequence recording walk-1 --size 1600x900 --dlss quality --sampling balanced --fps 30 --warmup 48 --passes 1 --output timings
python tools/bench/live.py --phase advance walk-1
java --enable-native-access=ALL-UNNAMED -cp $jar $main preview coast.sgscene coast.csv --size 1600x900 --dlss quality --sampling balanced --warmup 48 --frames 180 --output timings
python tools/bench/live.py coast.csv
```

Every row represents one synchronous render call. `warmup` has a negative
pass index and holds the first pose. `advance` is the first pass at a new
timestamp after the first pose. `hold` includes measured draws at the first
pose and extra passes at each timestamp. With zero warmup the first hold
also pays startup costs. The summary separates phases.

| Field | Measurement |
| --- | --- |
| `gpu_ms` | CUDA event interval, including waits on the render stream |
| `prepare_ms` | Time for the Java playback step, including mesh uploads, charged once per timestamp |
| `draw_ms` | Elapsed time through the synchronized render call, any required camera correction and motion reset |
| `wall_ms` | Preparation plus draw. Excludes timing readouts, logging, PNG readback and writing |
| `exposure`, `medium` | Exposure and effective unsigned material word of the completed frame |
| `in_w`, `in_h`, `out_w`, `out_h` | Internal and display dimensions |

Use `python tools/bench/live.py --abba --phase advance A1 B1 B2 A2`
to compare the median and mean in both orders. It checks frame times,
passes and dimensions. Check your scene, settings and GPU load separately.
Use `--first-frame` and `--end-frame` to isolate a particular event.
These headless costs exclude Minecraft, GL presentation and simulation.
Direct image output incurs extra work outside the measured interval.

For an optimization intended to preserve the image, add
`--verify-history` to the timing comparison. The selected draws must
have identical frame numbers, times, pass indices, dimensions, exposure
and camera medium in every file. Without `--phase` this covers advance
and hold. Request `--phase warmup` separately if startup also matters.
The check is exact and can flag a rounding difference. Passing it does
not establish equal radiance. Use [raw signed samples](testing.md#spectral-reconstruction-and-movie-io)
or compare the matching `--output both` images as well.

## Measurements

RTX 5060 Laptop, Windows, driver 621.47. Each four-entry row is in test
order, earlier build, candidate, candidate, earlier build. The scenes are
captures of real game geometry. The timings exclude unrelated game work.

### Grouping surviving scalar wavelengths

The fixed scalar kernel still groups traversals by hit material. A ray can
scatter before reaching the surface, or test a lamp and then terminate at
roulette. For surviving lanes the last hit object is a poor predictor of
the next branch. Clear it with `optixMakeNopHitObject` and supply two bits
to `optixReorder`. The high bit selects a volume event and the low bit
indicates an occupied medium. See the
[OptiX 8.1 reordering API](https://raytracing-docs.nvidia.com/optix8/guide/optix_guide.241022.A4.pdf#page=100).
Neither step consumes a random variate. The live state reported by the
driver went from 320 to 224 bytes on this build. The four-lane walk,
programmable bank and photo estimator keep their own schedules.

The table isolates the scheduling change using identical host code.
The output was 1600 × 900, DLSS Quality at 1067 × 600, balanced spectral,
one pass per pose, 48 warmup draws and synchronous transmission setup.
Numbers are **mean wall ms per advancing draw**, including host preparation.
The camera was sampled at 30 Hz of scene time, independent of render speed.

| Sequence | Steps | Previous | Candidate | Candidate | Previous | Time difference in the two pairs |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| Boat turning | 189 | 49.868 | 43.364 | 41.346 | 50.604 | −13.0%, −18.3% |
| Dive | 150 | 43.060 | 42.076 | 40.879 | 43.130 | −2.3%, −5.2% |
| Shower on the shore | 180 | 39.341 | 35.092 | 36.797 | 39.326 | −10.8%, −6.4% |
| Interior | 180 | 29.446 | 29.589 | 29.527 | 28.563 | +0.5%, +3.4% |

The interior lost time in both pairs. The high water coverage cases gained
the most. Exposure and effective camera medium matched on all 699 steps.
For three other fixed camera comparisons at 272 × 153, eight frames each,
all 998,784 signed samples matched bit for bit. Two moving shots at 800 × 450,
two passes per frame, produced the same 30 PNG files as the control. These
measurements are for this driver and scene set. They do not predict speed
on hardware without shader execution reordering.

An isolated repeat in the interior with the two packaged builds gave
31.607 / 31.399 / 31.746 / 31.798 ms in the same order. Both pairs changed
sign (−0.66% and −0.16%) and the exposure and medium still matched at all
180 poses. Treat this small difference as unresolved. The change does not
guarantee an improvement when few scalar paths survive.

### Starting with an empty OptiX cache

Each trial used its own empty `OPTIX_CACHE_PATH`. For a 12-frame
`RtDlss` replay (1280 by 720, mode 2, flags 1039), total process times
including JVM startup and PNG output were 45.558, 18.781, 17.758 and
43.785 seconds. Loading the full RGB module took 29.081 and 28.178 s.
The dedicated camera took 1.963 and 1.975 s. The separate wavelength
module took 11.689, 11.342, 10.968 and 10.947 s. The RGB control replay
matched all six movies of 12 raw frames. In spectral mode the dedicated
camera uses the programmable camera for both banks. The largest relative
RMS against the older fixed camera over one such movie was 0.5063%.

A second cold test isolated the optional transmission module. It used
86 `RtTime` frames of the shallows, flags 1039, DLSS mode 2, 1067 by 600
to 1600 by 900, weather advanced and the light look on. The mandatory
programs were still synchronous in both versions. Times in the last
column span log creation to last write, including JVM startup. The
other columns time the render call and GPU, in milliseconds.

| Load strategy | First call | Slowest later call | Last call | GPU median | GPU p90 | Whole run, s |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Block | 12880 | 3702 | 64.0 | 64.4 | 66.9 | 25.11 |
| Background | 10944 | 158 | 63.3 | 64.7 | 127.4 | 21.66 |
| Background | 11181 | 163 | 62.8 | 64.9 | 126.5 | 22.00 |
| Block | 10516 | 3353 | 63.6 | 64.9 | 66.7 | 22.23 |

The first queued frame was number 35 in both background runs (zero
based). Until then, all wavelengths took the slower inline path. The
higher GPU p90 includes that period. The main benefit here is avoiding
a multi-second pause partway through camera movement.

### Scheduling experiments

Earlier builds tested first moving three siblings to a scalar kernel,
then moving all four followed by a separate reflection. Medians in
milliseconds at the same display size, flags and mode as above, after
discarding the first third of each run. The first two pairs compare
inline with three siblings. The second two compare three siblings with
four. They predate the bounded production allocator.

| Capture | Inline, three, three, inline | Three, four, four, three |
| --- | --- | --- |
| Shallows | 121.750 80.318 80.277 121.828 | 80.341 63.715 63.616 80.380 |
| Diving | 53.469 52.139 53.115 53.512 | 52.152 53.211 53.216 51.960 |
| Greenhouse | 81.032 66.171 66.255 81.215 | 66.341 62.334 62.331 66.236 |
| Rain walk | 106.620 71.262 71.523 106.772 | 71.291 58.392 58.425 71.468 |

An underwater view without many entering packets gained little. Above
the water and around glass panes the separation avoids carrying four
wavelengths through a path with only one active lane.

### Raw replay

[TransmissionTest](../tests/TransmissionTest.java) uses a flat glass
plane and a light, then a custom proposal and detector. The QA driver
requires counted queue overflow with a 1 MiB limit and a successful
launch at full capacity. The largest measured relative RMS on this
fixture was below 8e-8. [TransportReplay](../tests/TransportReplay.java)
checks every film weight and compares each signed linear channel before
accumulation, a stronger test than comparing tone-mapped stills.

Six captures used flags 1061, 16 frames of 256 by 160. The table compares
the first bounded queue build with its forced inline path. The maximum
is an absolute difference in a single signed channel. The column on the
right limits the queue to 10,922 packets. Changes in floating point
evaluation can change individual path decisions, particularly in water.
This experiment does not establish bitwise identity or convergence.

| Capture | Full relative RMS | Max | Limited relative RMS |
| --- | ---: | ---: | ---: |
| Shallows | 9.76e-5 | .0346 | 7.17e-5 |
| Diving | 3.91e-5 | .0317 | 3.91e-5 |
| Kelp | 3.91e-4 | .2018 | 3.91e-4 |
| Greenhouse | 2.12e-5 | .0371 | 2.12e-5 |
| Rain walk | 2.87e-5 | .00141 | 3.68e-7 |
| Loft | 9.93e-9 | .000002 | 9.93e-9 |

A separate 24-frame replay of the shallows, greenhouse and rain walk
used flags 1029 and [oxygen-bands.sgi](../examples/packs/oxygen-bands.sgi).
The largest relative RMS was 5.36e-8. The offline path tracer, bidirectional
integrators and Adaptive retain their own stacks and sampling contracts.
See the [transport experiments](transport-validation.md).

### Programmed spectral preview

Interactive walks inline the optical helpers which the offline programs
share between kernels. The waterfall and solar proposal routines stay
out of line for the fixed four-lane kernel. The programmable kernels and
the scalar transmission pass expand both. The comparison below used
[oxygen-bands.sgi](../examples/packs/oxygen-bands.sgi), flags 1039,
12 bounces, the animated weather, DLSS mode 2 at 1067 by 600 to
1600 by 900, the light look, 123 frames and synchronous transmission
preparation. The four columns show the first and last runs in the same
order as the experiment. Intermediate variants explored which individual
routines to expand. Entries are median GPU milliseconds after warm-up.

| Camera | Earlier | Inline | Inline | Earlier |
| --- | ---: | ---: | ---: | ---: |
| Shallows | 138.170 | 88.488 | 88.394 | 126.994 |
| Diving | 110.196 | 73.675 | 73.920 | 105.878 |
| Greenhouse | 119.921 | 79.869 | 80.162 | 116.220 |

Two independent optimisations address the remaining cost of a large
pack. [Host reduction](../native/graphics_fold.h) drops expressions whose
weight is provably zero for this frame. It verifies the revised program
again and keeps the original environment dependencies for cached sky
updates. It never removes a stage, estimates a transcendental function
or alters the camera stored on disk.

The first custom spectrum requested through `NativeBridge.prepareLive`
can use [OptiX bound values](https://raytracing-docs.nvidia.com/optix8/api/OptiX_API_Reference.pdf#page=88)
for the launch stage mask. This lets the driver discard unreachable
branches. All instructions, curve ordinates and time-varying inputs remain
dynamic. The host verifies every stage, including the need for a complete
post image. Only an exact mask match selects the linked program. The
renderer also retains an independent general program for different
masks, plus the fixed walk. A link failure retries without a bound value.
`SPECTRALGI_SPECIALIZE=0` disables the extra bank for diagnosis.

This second experiment used independent runs in a separate session, 122
frames and the full sampling budget. The control already had the inline
changes above. It used a daytime camera, so the night-time source in
this particular pack had zero weight. Times depend on the scene, the
installed stages, the compiler and the system's GPU power budget.

| Camera | Control | Reduction | Bound | Both | Both | Bound | Reduction | Control |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Shallows | 76.959 | 64.506 | 68.267 | 56.973 | 57.224 | 68.470 | 64.881 | 77.586 |
| Diving | 63.153 | 51.135 | 59.730 | 45.880 | 46.937 | 57.417 | 51.737 | 63.969 |
| Greenhouse | 68.676 | 62.645 | 63.785 | 55.388 | 55.429 | 61.586 | 63.475 | 69.745 |

Signed replay of the shallows used 23 solar directions including both
sunrise and sunset, six 192 by 108 frames each, flags 1029. All four
paths gave the same 138 raw frames byte for byte. This test exposed a
cache error. The sun and moon used to share one directional bin at the
horizon. A positive elevation in that bin now has its own key.
[SkyTransportTest](../tests/SkyTransportTest.java) crosses the boundary
in both directions.

### Cost in variance

With 512 raw frames at 176 by 99, 12 bounces, no DLSS or film processing,
the table gives change in mean signed relative luminance as a percentage
of Full and the ratio of single-frame luminance variance to Full. The
means have sampling uncertainty. A larger variance ratio makes the same
noise level more expensive to obtain by accumulating frames.

| Capture | Balanced mean | Fast mean | Balanced variance | Fast variance |
| --- | ---: | ---: | ---: | ---: |
| Shallows | +0.0476% | +0.0321% | 1.214 | 1.545 |
| Diving | +0.0731% | +0.0603% | 1.127 | 1.290 |
| Greenhouse | −0.0059% | −0.0031% | 1.021 | 1.065 |
| Rain walk | +0.0039% | +0.0300% | 1.250 | 1.717 |

Before reserving proposals for the submerged sun, Shallows gave 1.869
and 3.502. A separate controlled timing experiment toggled just the
sampling rule in the same experimental kernel. Two runs in reverse
order, 112 frames each, used the same 1067 by 600 DLSS setup as above.

| Water camera | Full | Balanced, earlier | Balanced, guided | Fast, earlier | Fast, guided |
| --- | ---: | ---: | ---: | ---: | ---: |
| Shallows | 49.29 ms | 34.68 ms | 36.43 ms | 30.52 ms | 32.92 ms |
| Diving | 33.31 ms | 26.70 ms | 27.76 ms | 23.77 ms | 25.49 ms |

Use Full for inspecting a material or comparing two wavelength programs.

### End-to-end replay with the extended sky

A repeat of the four captures used `RtTime` with 154 frames per run,
12 bounces, DLSS mode 2 from 1067 by 600 to 1600 by 900, animated weather,
the light look and synchronous transmission preparation. Each entry is
the GPU median of the final 103 frames in milliseconds. Read the columns
from left to right for the first round and from right to left for the
second. The earlier full-budget build predates the separate transmission
queue. The later build includes cloud spectra, the HYG shader paths and
the refracted-light guide. These existing daytime captures do not
exercise the cost of a visible night sky.

| Scene | Earlier Full | Full | Balanced | Fast |
| --- | ---: | ---: | ---: | ---: |
| Shallows | 124.327 / 124.094 | 52.879 / 52.055 | 38.726 / 39.182 | 34.974 / 37.295 |
| Greenhouse | 77.042 / 80.980 | 42.888 / 42.941 | 33.258 / 33.219 | 30.623 / 36.102 |
| Diving | 55.666 / 55.852 | 35.845 / 35.834 | 29.848 / 29.824 | 27.365 / 32.659 |
| Rain walk | 111.849 / 107.122 | 49.398 / 49.266 | 36.836 / 36.809 | 33.697 / 33.540 |

Fast was slower than Balanced on two return legs. The first Full
shallows run also spent 13.14 s on the third frame waiting for the
transmission program, outside the reported interval. This setting forces
synchronous loading for comparison. See the empty-cache measurements
above for the tradeoff in normal play.

## Comparing raw live noise and display flicker

Compile [LiveNoise.java](../tests/LiveNoise.java) once against a jar with
the same native bridge. Run the same static scene list in the same order
with the two builds. Use flags 1037 for full and 3085 for balanced. Give
each JVM a fresh start. In PowerShell, with the two jars in `$a` and `$b`
and the scenes in `$scenes`, run

```powershell
javac --release 21 -proc:none -cp $a -d build/noise tests/LiveNoise.java
$previousSample = $env:SPECTRALGI_READ_SAMPLE
$previousSync = $env:SPECTRALGI_TRANSMISSION_SYNC
try {
    $env:SPECTRALGI_READ_SAMPLE = "1"
    $env:SPECTRALGI_TRANSMISSION_SYNC = "1"
    foreach ($jar in @($a, $b)) {
        java --enable-native-access=ALL-UNNAMED -cp "build/noise;$jar" -Dframes=512 -Dflags=3085 -Dpeaks=8 dev.spectralgi.LiveNoise @scenes |
            Set-Content -Encoding utf8 "$jar.noise"
        if ($LASTEXITCODE) { throw "Noise test failed" }
    }
    python tools/bench/noise.py "$a.noise" "$b.noise"
} finally {
    $env:SPECTRALGI_READ_SAMPLE = $previousSample
    $env:SPECTRALGI_TRANSMISSION_SYNC = $previousSync
}
```

The program reads one scene-linear buffer per pass at 224 × 126 by
default. It measures non-overlapping blocks of 1, 2, 4 and 8 frames in
each half of the run. The relative metrics divide a pixel's sample
variance by the square of its mean luminance in the other half, floored
at 5% of that half's image mean. RGB variance averages the three channel
variances. The last column is the 95th percentile across pixels of this
relative RGB variance. The optional peak records give zero-based frame and
pixel coordinates (origin at the bottom left) and the other half's mean
luminance at that location. No peaks are removed from the statistics.

Use `-Dflags=13` for the RGB walk or `-Dflags=1037` for its four-lane
spectral counterpart with the same base flags. For an isolated medium test,
add `"-Dfog=0.022,64,5,0.72"` or
`"-DfogVolumes=4,63.5,9,2.4,.9,1.6,.08"`. These replace the recorded height
profile and local volumes respectively. Set either to `off` to clear it.
Use `"-Dbubbles=1,0"` for the automatic waterfall source alone or
`"-DbubbleVolumes=4,61,9,1,.6,1,.8"` for an authored underwater cloud.
These two controls also work in `PacketBench`. For a matched test,
start with the same submerged snapshot and hold all other settings fixed.
Use `"-Dregion=178,123,202,62"` to measure a 202 × 62 patch starting
178 pixels from the left and 123 from the bottom. The full image still
renders. Only the statistics and their luminance floor use the patch.
Reported peaks retain film coordinates. The comparison script checks
that regions and explicit medium overrides match in the two logs.

Use `-Dskip=512` to advance the stream by 512 extra frames before
scoring. A second run with a larger skip can check a disjoint range of
sample indices. Changing the range does not make correlated samples
independent. The comparison script requires matching ranges. Peak frame
numbers include the skipped frames.

Add `-Dtiming=true` to both runs to report mean, median and 95th percentile
GPU frame durations. The comparison also gives the ratios of eight-frame
RGB variance times mean GPU time, both absolute and relative. Lower
is better at a fixed budget if the variance scales inversely with time.
The timings cover the full render even when measuring a rectangle. Use
a warm shader cache, skip startup frames and repeat with the order
reversed. The GPU event excludes Java readback and statistics.

To test the reconstructed display, pass `-Ddisplay=true -Dwidth=640
-Dheight=360` before the class name with the NGX build. This mode runs
48 warmup frames at DLSS Quality per scene, disables bloom and night
adaptation, checks that DLSS stays active, and reads normalized 8-bit
RGB after display mapping. Its Y is a weighted average of display codes,
not radiance. The comparison script rejects mixed raw/display runs. A
change in static display variance is evidence about flicker at this
camera, resolution and exposure. Also check raw radiance for bias and
moving shots for ghosting. Add `-Dclassic=true` to `-Ddisplay=true`
to run at native resolution without DLSS. This keeps the 48 warmup
frames and uses the denoising bit from the flags. The report identifies
the display path. Compare separate runs of the same path and use the
timing replay above to measure the cost.

In the comparison, ratios below one mean less variance except for the
mean luminance column, where agreement is the goal. Look at individual
scenes as well as the median and geometric mean. Rare paths can dominate
the arithmetic spatial mean. These are diagnostics of the raw estimator.
They do not measure temporal reconstruction or frame rate.

### A test that did not transfer to the display

Two experimental water proposals gave a useful counterexample on the
5060 Laptop. The first allocated 90% of the secondary Fresnel choice
to reflection when a horizontal water surface viewed from air could
reflect the sun. The second also resampled eight solar candidates.
Both corrected for their changed selection probabilities. The released
walk retains the original sampling.

Balanced at depth five, eight-frame mean RGB variance relative to the
original. Raw used 1024 frames at 288 × 162. Display used DLSS Quality,
48 warmup frames, then either 256 or 768 frames at the stated output
size. The two baseline runs agreed to the printed precision at both sizes.

| Camera and proposal | Raw | Display 640 × 360 | Display 768 × 432 |
| --- | ---: | ---: | ---: |
| Cabin, Fresnel | 0.227 | 1.078 | 1.063 |
| Cabin, both | 0.192 | 1.076 | 1.031 |
| Pier, Fresnel | 0.167 | 1.011 | 1.005 |
| Pier, both | 0.061 | 1.010 | 1.023 |

A rare bright path has much more influence on raw variance than on
bounded display codes. More frequent hits also changed the cabin's
display mean by up to 1.3%. This test does not isolate how much of
the difference came from the reconstruction, tone mapping or size.

## Reflected sun through mist in RGB reference mode

The camera can see a lamp through a droplet cloud even if the lamp lies
outside the frame. The RGB walk now samples a collision in that cloud.
Both the spectral and RGB camera walks integrate the actual light paths
instead of putting an extra glow over the final image.

Two families of very bright samples occurred above a lake. In one, a
collision in air scatters light from the solar disk reflected by a wave.
In another the camera ray first enters the water. Light travels from
the bed to the air through a different point on the wave. A closer look
at the second path found no air collision at all.

The [RGB reference guide](../native/live/solar_pool.cuh) handles both.
In air it estimates the projected level, then combines the phase law
with an elliptical distribution over reflected directions. In water it
mixes an ordinary BSDF or phase draw with a broad refracted direction
and, near the surface, the apparent disk from the local wave Jacobian.
The ordinary proposal keeps support. The estimator accounts for all
three densities and corrects the Fresnel probability at a possible
reflection. The actual ray still tests visibility and the exact interface.

When dispersion is active, the RGB reference walk chooses a provisional
band at a smooth interface. All three indices produce the same mirror
direction. If the path reflects, it can therefore keep all three
components. For band `i` the multiplier is `F_i / mean(q)`, where
`F_i` is the physical Fresnel reflectance and `q` contains the actual
reflection probabilities for all bands, including the preference for
solar glints. A transmitted path keeps only its selected band with
multiplier `3 (1 - F_i) / (1 - q_i)`. Once a band has refracted, later
reflections cannot restore the others. A rough interface also commits
to its selected band. The continuous spectral walk uses its own
four-wavelength probabilities.

Use `-Dflags=37` with the raw readback above to measure each new sample
before it enters the reference average. Reference has no real-time
bounce cap. The no-NEE diagnostic disables this guide. Regular play,
both with and without DLSS, keeps the original phase proposals. In the
mixed fog replay a candidate with much lower raw variance still raised
eight-frame relative RGB variance of the classic display by 34%.

### Checks

* [MistMirrorTest](../tests/MistMirrorTest.java) places an opaque roof
  between a thin plume and the sun. A flat pool is the only direct
  reflected path. The first-order solution uses measured disk radiance,
  solar solid angle, the phase law, smooth Fresnel and integrated density.
* [shore_reflection.cpp](../tests/native/shore_reflection.cpp) checks a
  different measure for each case. Numerical quadrature over a surface
  rectangle tests the air side. Below a flat interface, projected solid
  angle is scaled by the inverse squared index. At three sun elevations
  the latter agreed to 0.5% on the CPU.
* A 160×90 capture from a wooden landing used 5120 samples and a 51×16
  bottom-left rectangle starting at (44,30). Adding the underwater
  proposal to the air proposal in thin mist changed the peak luminance
  from 9356 to 1036 and eight-frame RGB variance from 61.3 to 1.10. In
  the same view at full density (thin used 19%) the variance went from
  69.6 to 9.38. With both mist and height fog it went from 38.9 to 38.4
  and the peak remained 42550. Those numbers describe one random stream,
  not a bound on the error. No samples were removed.
