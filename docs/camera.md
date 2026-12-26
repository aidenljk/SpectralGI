# Camera, focus and the pupil

## Photograph

All offline estimators start with a pinhole. In the offline options, choose
an aperture and a focus distance under **Lens** to enable optical depth of
field. The default leaves the original sampling sequence alone. Old scene
files keep their camera block and existing jobs keep their framing.

```sh
java --enable-native-access=ALL-UNNAMED -cp spectralgi-0.5.0.jar dev.spectralgi.Headless photo garden.sgscene lamp --integrator path --size 1920x1080 --samples 512 --focus 1.86 --f-stop 1.4 --sensor-width 65 --blades 7 --blade-angle 17 --squeeze .8
```

| Photo / cinema option | Meaning | Default | Range |
| --- | --- | ---: | --- |
| `--focus` | Axial distance from the eye in blocks | 5 | 0.01 to 1,000,000 |
| `--f-stop` | Nominal focal length divided by entrance pupil diameter | 0 | 0 for pinhole, 0.1 to 128 for lens |
| `--sensor-width` | Physical image width in millimetres | 36 | 1 to 300 |
| `--blades` | Number of vertices of a regular inscribed polygon | 0 | 0 for a disk or 3 to 16 |
| `--blade-angle` | Counterclockwise angle in degrees before squeeze | 0 | −360 to 360 |
| `--squeeze` | Horizontal over vertical stretch ratio | 1 | 0.125 to 8 |

One block represents a metre. A narrower field of view, a larger sensor or
a smaller f-number typically increases defocus. A wide Minecraft view on a
36 mm sensor has a very short focal length and substantial depth of field.
For a close-up, start near a 30 degree vertical field of view. Read a depth
EXR from a pinhole photo to place the subject. Depth is measured down the
view axis. For an off-centre subject the Euclidean range is longer.
Transparent surfaces and refraction can shift apparent focus.

## Camera paths and live playback

The live and offline renderers both accept the same recording directory.
A live sequence reads the captured geometry, texture patches, camera,
environment and optional `track.txt` and `weather.txt`. For a quick test,
try an output range. Written filenames retain the original frame numbers.
`--first-frame` is inclusive and `--end-frame` is exclusive.

```sh
java --enable-native-access=ALL-UNNAMED -cp spectralgi-0.5.0.jar dev.spectralgi.Headless sequence recording preview --size 1280x720 --fps 30 --dlss quality --transport spectral --sampling balanced --passes 4 --warmup 30 --first-frame 30 --end-frame 90
```

`--track` and `--weather-track` override the corresponding files without
editing the directory. A separate scene snapshot can still be paired with
a weather track for a fixed-camera sequence. Live previews use the pinhole
camera and the live exposure meter. Lens blur, focus pulls and accumulation
of per-frame samples belong to the offline cinema command. Starting in the
middle reconstructs all persistent mesh and atlas changes. The live denoiser
starts with a fresh history and settles on the first requested frame.

For the camera, write **seconds, world X Y Z, yaw, pitch, vertical FOV and
optional roll** in degrees. Positive pitch looks down. Yaw zero looks towards
+Z. Positive roll turns the right edge of the sensor towards camera up.
`#` starts a comment. Keep times distinct and nonnegative, pitch within
±90 degrees and FOV strictly between 0 and 180 degrees.

```text
curve smooth
# sec x       y     z       yaw  pitch  fov  roll
0     1060.5  66    824.5   214    19    60    0
1.5   1062.2  63.2  822.6   316    -4    72   -2
2.4   1065.7  61.4  827.2   324   -50    84    4
3.1   1067.7  60.6  829.1   324   -58    86    5
```

- `curve smooth` uses a time-weighted, shape-preserving cubic for each
  component. Equal values hold, reversals ease through zero speed and
  unevenly spaced samples of constant velocity remain on the same line.
- `curve linear` joins samples directly. `curve hold` cuts at each key.
- `curve catmull` is the legacy Catmull–Rom path and the default. It may
  overshoot at sharp turns. Both yaw and roll take the short way across
  a wrap. Insert intermediate keys for a long rotation.

A single pose holds for the recording. Two or more poses set the final
time of the shot. The camera path only moves the viewpoint. Its current
medium is probed on the replayed geometry, including when a new path
passes below water. A recorded camera without a path preserves the game's
air/water flag. The displaced near surface can refine either result.

Use [`CameraTrack`](../src/main/java/dev/spectralgi/api/CameraTrack.java)
to evaluate a path in a headless tool. `track.at(time).apply(camera, ox, oz)`
writes position, basis and FOV into an owned camera. It leaves aspect ratio,
events, exposure, lens and graphics stages intact. See the
[recording writer example](../examples/cinema/README.md) for animating
geometry and water in the same shot.

### Reframing one capture

Run `Headless inspect lake.sgscene`. Copy the numbers following
`Camera key` to a plain text file such as `pose.txt`. A single line
holds a pose. To tilt down by four degrees, add four to the pitch
column. The position is in world coordinates even in a scene captured
far from the origin.

```powershell
java --enable-native-access=ALL-UNNAMED -cp spectralgi-0.5.0.jar dev.spectralgi.Headless photo lake.sgscene bank --size 960x540 --samples 32 --track pose.txt --at 0
```

Use the same arguments with `preview` or `bake` to test the view or
save the edit. When both `--track` and `--weather-track` are present,
`--at` selects one instant in seconds on both. Geometry and captured
entities stay at the recorded time. A still keeps the original camera
medium by default. Add `--camera-medium probe` for a new position that
might be submerged. Moving the camera cannot reveal geometry omitted
from the capture.

In an extension, `CameraTrack.Key.fromCamera(time, camera, ox, oz).line()`
exports the same format. The conversion checks the recorded basis.
Looking straight up or down, the exported key uses zero yaw and absorbs
the remaining rotation into roll.

## Cinema and a rack focus

A recording directory contains `base.sgscene`, optional `frames.bin.gz`
and `textures.bin.gz`, an optional camera spline in `track.txt`, and an
optional independent focus track in `focus.txt`. A fixed-camera focus pull
only needs the base scene and the focus track. The same directory can go
through the in-game queue. The exported job includes the track.

```text
# seconds   focus in blocks
0.00        1.86
0.30        1.86
1.55        4.97
2.00        4.97
```

Use strictly increasing, non-negative times. A hold is two keys with the
same focus distance. Endpoints are held outside the key range. The
interpolant is a shape-preserving cubic in reciprocal distance, with zero
speed at either end, holds and changes of direction. This keeps a near
subject from sweeping through focus abruptly after a long approach from
infinity. The focus track can set the duration when there is no recorded
animation and at most one camera key. Multiple camera keys trim the clip.
An existing focus track requires a positive f-number.

```sh
java --enable-native-access=ALL-UNNAMED -cp spectralgi-0.5.0.jar dev.spectralgi.Headless cinema recording take-01 --fps 24 --size 1280x720 --samples 128 --integrator path --f-stop 1 --sensor-width 65 --blades 7 --blade-angle 17 --squeeze .8 --denoiser temporal
```

The CLI creates a new directory at `spectralgi/renders/take-01`.
It writes linear EXR frames, display PNGs and a manifest. For a finite
aperture, `optics.txt` records the effective focus and focal length for
each frame. A two-second pull at 24 fps includes both endpoints, 49 frames.
The default budget is per pixel per frame. An open shutter uses that budget
at every sampled time. Cinema supports native and Java estimators.
Use `--denoiser none` to inspect the raw sequence or `oidn` to denoise
frames independently. External estimators can use the
[Java camera API](ray-queries.md).

### Recording and transfer

F10 starts and stops an in-game take. The detached base snapshot compresses
in the background. Its copy can still stall the render thread briefly.
The first complete traced frame after the copy has timestamp zero. A
normally stopped recording is published only when the base and changes
are saved. If recording fails, the error includes the recovery location.
Keep that directory until you verify its contents. A partial compressed
stream may need recovery.

A queue export (`.sgjob`) contains the source and settings. It leaves
rendered frames and checkpoint data out. Imports stream into a private
directory on the destination volume and move the result into place.
The [archive reader](../src/main/java/dev/spectralgi/JobArchive.java)
checks available space and accepts up to 32 GiB uncompressed across
200,000 entries. Leave room for new output frames as well.

## Exposure over time

`--shutter-angle 180` exposes for half a frame period. At 24 fps that
is 1/48 s. The [shutter](../src/main/java/dev/spectralgi/api/Shutter.java)
defaults to an instant. Opening it selects nine equal intervals unless
you set `--time-samples`. Supplying a count above one by itself selects
180 degrees. Angles can run through 360 degrees. An open shutter accepts
2–256 intervals. Each one gets the **full** sample, time and noise budget.
For example, the following shot uses 9 × 32 = 288 path samples per pixel
per output frame.

```powershell
java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.5.0.jar dev.spectralgi.Headless cinema recording move-01 --fps 24 --size 1280x720 --shutter-angle 180 --time-samples 9 --samples 32 --integrator path --denoiser oidn --output png
```

Time is sampled at the midpoint of each interval around the output
timestamp. Endpoint poses hold beyond the take. Frame ranges keep the
original timing, including the intervals outside the selected range.

On the GPU, automatic Adaptive with merging disabled can inherit guides
and tile decisions from earlier exposures. This also applies to combined
CPU and GPU runs. Reusing the random draws that
trained those decisions would correlate the choice of estimator with
the next film. This mode uses `Shutter.exposureSeed(base, frame, index)`
with the absolute output frame and a zero-based time sample. It resets
training before the 24-bit sequence repeats after 16,777,216 exposures.
The same slice uses the same streams in a resumed job, although a cold
restart can make different sampling decisions from a continuous take.
Choose a new output name for a take begun with the older stream policy.
Other modes, including CPU-only rendering, retain the original `Shutter.seed(base, index)` correspondence
across frames. An extension can choose either policy for its own draws.

Each sample advances the camera, focus, geometry and weather before
transport. This lets reflections, shadows, refraction and secondary
lighting move with the object. Use more intervals for fast nearby edges
that leave several distinct images. See also the discussion of time
sampling in [Physically Based Rendering](https://pbr-book.org/4ed/Cameras_and_Film/Camera_Interface).

Both `sequence` on a recording and `cinema` accept `--interpolate on`.
It is on by default for an open shutter. The decoder looks ahead one
game frame. Continuous changes include the eye in world space, projection,
camera basis, recorded clock, wind displacement, surviving impacts and
matching hull history. Height fog interpolates while enabled at both keys.
Local fog volumes follow their list index when the count matches. Their
world centres, radii and densities interpolate across origin changes.
A large centre jump holds the old puff until the next key. To fade a
group in, keep the list order and begin with zero extinction.
The single captured entity section interpolates
vertex positions when the UV and material layout still matches. This
is linear vertex motion. Small rotations can contract an edge. A topology
change, teleport or update beyond the 8 MiB look-ahead window keeps the
current model until the next key. Terrain, atlas writes, programs and
event births switch at their recorded times. `--interpolate off` holds
recorded states while explicit camera, focus and weather tracks continue
to evaluate at each sample.

At exact recorded times the game supplies the underwater state. In between
a wet and a dry key, the geometric probe resolves the eye against that
sample's prepared surface. The same probe follows a free camera. This
matters when a boat, wave or hull exclusion moves between frames. A
large camera cut holds the last recorded pose through the cut.

For a fast turn on the captured lake, 7 shutter samples at 12 fps and
180° left distinct copies of the treetops. Raising the count to 41 made
the sweep much smoother. This also increased the path count from 112
to 656 per pixel at 16 paths per time. For a consistent work budget,
compare an instantaneous shot with the same total sample count first.

The [shutter film](../src/main/java/dev/spectralgi/ShutterFilm.java)
averages signed linear radiance with a double-precision sum before
denoising, display and post effects. The average is independent of the
number of paths a given interval took. Brightness of a steady scene
therefore stays fixed. Motion, depth, exposure and camera metadata come
from the middle sample, rounded toward the later sample for an even
count. Albedo, normals and specular guides are averaged. A single motion
vector cannot represent every layer of a blurred pixel. For a master
with rapid occlusion changes, compare independent OIDN or raw film with
temporal denoising.

The weather plate retains the correlation between precipitation opacity
and moving background radiance. Its weighted RGB includes the signed
correction `mean(alpha) * mean(background) - mean(alpha * background)`.
Compositing over the matching raw film reproduces the average of the
instantaneous composites. Reusing it over an unrelated plate can leave
edge residuals. A display transform or PNG conversion belongs after this
composition. Stellar guides use all sampled directions when they fit the
sparse guide budget. A frame cancelled mid-exposure restarts in full.

## Weather tracks

A folder with `base.sgscene` and `weather.txt` is enough to render a time-lapse
or a storm. A recording may also include a moving camera, focus keys and world
events. With no world frames and at most one pose key, the longest of the pose,
focus and weather tracks sets the duration. Otherwise the recording or camera
cut sets the duration. The film includes the last key if it falls on a frame.
The input remains unchanged. Output includes a copy of the active weather file.
Use a fresh output directory when editing an existing take.

Start with [sunrise](../examples/weather/sunrise.txt) for an east-facing camera,
or [a shower](../examples/weather/shower.txt) over water. Name the file
`weather.txt` for cinema. UTF-8, whitespace, blank lines and `#` comments are
accepted. With positional rows keep the same 4, 9, 13, 17, 19, 21 or
23 fields throughout. With a `channels` header keep the first four
fields, then supply the groups named on that line, in order.

| Fields | Meaning |
| --- | --- |
| 1–2 | Shot seconds, elapsed simulation seconds. Both begin at zero. Shot time increases strictly. Hold simulation time to freeze motion. |
| 3–4 | Wind velocity X, Z in blocks/s. Magnitude up to 28. |
| 5–9 | Cloud cover, regional rain, thunder, signed local precipitation and wetness. Values from 0 to 1, with −1 to 0 for snow. A roof can have zero local precipitation during regional rain. |
| 10–13 | Solar azimuth from +X toward +Z and elevation in degrees, then daylight and moon strengths from 0 to 1. Elevation lies between −90 and 90. Write 350 to 370 for a short turn through the +X direction. |
| 14–17 | [Height fog](../examples/weather/valley.txt) extinction per block, absolute base Y, falloff in blocks and mean cosine. Zero extinction clears the layer. A positive density in the offline job overrides the track. |

For [surface snow](../examples/weather/powder.txt), append fields 18 and 19
to the 17-field row. Supply water equivalent in mm (0–8) followed by
optical radius in µm (40–2000). Zero mass clears any recorded powder.
Snow grain area and mass interpolate linearly in shot time. For example,
0.5 mm at 100 µm and 1 mm at 200 µm have equal total area. Halfway
between them the layer has 0.75 mm at 150 µm. A bare key contributes no
area. As with rain, a directed precipitation key replaces the biome
field. This produces uniform climate over the shot. The shelter and
slope tests still run at each surface.

[Underwater bubbles](../examples/weather/undertow.txt) use fields 20
and 21 for waterfall and wake strength (0–4). At zero the automatic
source is silent. A track keeps any authored bubble volumes. These
keys can fade a source while simulation time stands still.

The final pair, fields 22 and 23, sets star and built-in aurora gains,
both from 0 to 8. A custom `airglow` in a pack is independent.

**Selecting groups.** The first non-comment line can name any subset
of `weather` (fields 5–9), `sun` (10–13), `fog` (14–17), `snow`
(18–19), `bubbles` (20–21) and `night` (22–23). Each name may appear
once. For example [polar night](../examples/weather/polar-night.txt)
changes the lights while preserving recorded rain and local snow.

```text
channels sun night
0 0 1.75 .46 36 -34 0 .50 1 0
4 8 1.25 .58 41 -36 0 .37 1.4 .35
```

A two-key `channels fog` shot needs only eight values on each line.
Without the header, a row of six or eight values is still an error.
Short rows never clear a field from an omitted group.

Other values interpolate linearly in shot time and hold at the ends. Wind displacement
is the integral of the interpolated velocity over **simulation** time, anchored
at the base scene. Jumping to a frame does not require replaying earlier weather.
A hold stops drift, falling motion, cloud evolution and wave time. Changing
strengths, wind or lighting keys during a hold can still change the appearance.
The track leaves all unkeyed parameters and recorded switches intact. Use a scene
captured with the sky, cloud, precipitation, wet material and water features you
want. A track cannot add missing geometry, particle events or flashes.

```powershell
$jar = 'build/libs/spectralgi-0.5.0.jar'
$main = 'dev.spectralgi.Headless'
$keys = 'examples/weather/shower.txt'
java --enable-native-access=ALL-UNNAMED -cp $jar $main preview coast.sgscene wet.png --weather-track $keys --at 4.25 --size 1280x720 --transport spectral --sampling balanced --dlss quality
java --enable-native-access=ALL-UNNAMED -cp $jar $main sequence coast.sgscene proof --weather-track $keys --size 1280x720 --fps 24 --warmup 30 --passes 2 --transport spectral --sampling balanced --dlss quality --convection on
ffmpeg -n -framerate 24 -i proof/frame-%05d.png -vf scale=out_color_matrix=bt709,format=yuv420p -colorspace bt709 -color_primaries bt709 -color_trc bt709 -c:v libx264 -crf 15 -movflags +faststart proof.mp4
java --enable-native-access=ALL-UNNAMED -cp $jar $main cinema recording storm --fps 24 --size 1280x720 --samples 128 --integrator path --denoiser temporal
```

`sequence` uploads a single capture once and advances the live renderer at fixed
times. It writes `frame-00000.png` onwards into a new directory, retaining
reconstruction and exposure history between frames. The first frame gets
`--warmup` extra passes (default 30). Each output time gets `--passes` live
draws (default 1). PNG compression and readback add wall time. A single
`preview` at the same time starts with fresh history. `bake`, `photo` and
`preview` accept `--weather-track` with `--at` for a single instant.
Use `cinema` for recorded geometry, camera motion, linear EXR frames and
independent offline sampling. Estimate space before a long take. At 1280×720,
145 uncompressed float RGB frames alone take about 1.49 GiB. Weather, denoised
layers, guides and per-frame PNGs add to that total.

## Storage and resume

For quick previews use `--output png`. For a master, keep a linear film.
Select the planes before rendering. Storage choices do not change the path budget.

| Cinema option | Output |
| --- | --- |
| `--output full` (default) | Raw RGB EXR and finished PNG. Weather layers and composites when active. |
| `--output png` | Finished display image with weather. No linear master. |
| `--output exr` | Raw RGB, any denoised output, the active weather layer and its composite. |
| `--output aov` | Reconstruction input containing the raw film, albedo, normal, motion, camera and any RR planes. Includes separate active weather and stellar guides. Defers denoising and display. |
| `--aov on` | Also save reconstruction inputs alongside the chosen image format. |

For example, preview frames 24 through 47 of a 24 fps take and then complete it.
Keep the same scene, tracks, program, estimator, seed and output settings.

```powershell
$shot = @('--enable-native-access=ALL-UNNAMED','-cp','build/libs/spectralgi-0.5.0.jar','dev.spectralgi.Headless','cinema','recording','preview-03','--weather-track','examples/weather/shower.txt','--fps','24','--output','png','--samples','32','--size','960x540','--integrator','path')
java @shot --first-frame 24 --end-frame 48
java @shot --resume on
```

The end is exclusive. Frame numbers, camera timing and reconstruction jitter
are absolute. `--track`, `--focus-track` and `--weather-track` override files
without editing the recording. The output contains `frames.index` with an
identity for this take and a record of each frame's published files. Resume
checks the inputs and verifies the length and CRC32C of every published
plane. Missing, truncated and damaged frames are retraced. Files that other
tools add later do not invalidate the frame. This detects accidental damage.
It provides no authentication. A stopped partial frame starts over. Queue
jobs resume by default. Command-line jobs opt in with `--resume on`. Use a
fresh output for a different sampling or display configuration, an old
index or an unindexed sequence.

One writer at a time holds the take's `.render.lock` file. The operating
system releases this lock when the process exits. Do not remove it to start
another renderer. Use separate output directories for parallel workers.

The renderer reconstructs prior geometry and pose on a seek. Temporal colour
history and adaptive sampling decisions start cold across gaps. To distribute
a film across workers, render AOVs in ranges and reconstruct in order over the
whole sequence. Preserve `-weather.exr` and `.sgstars` companions with the AOVs.
Use [the Java integrator interface](ray-queries.md#render-a-film) to run a
custom sampling loop for each frame.

## Image formation

The field of view is fixed independently for each captured camera pose.
For sensor width $S$ in metres, horizontal half-angle $\\theta$ and focal
distance $D$, the image distance $b$ and effective focal length $f$ are

$$b = \\frac{S}{2\\tan\\theta}, \\qquad f=\\frac{1}{1/b + 1/D}.$$

For f-number $N$ the unsqueezed pupil radius is $f/(2N)$. Squeeze $s$
scales its two axes by $\\sqrt s$ and $1/\\sqrt s$, preserving area.
The disk sampler uses the square root of a uniform radius variate.
In a polygon, the second variate picks one of the equal triangles and
a position along its chord. This consumes exactly two independent primary
samples for any aperture, including in primary-sample-space MLT.

In camera coordinates, a pinhole ray of slopes $(u,v)$ becomes a ray
from $(x,y,0)$ with slopes $(u-x/D,v-y/D)$. The pixel of a light vertex
relative to that pupil point uses the inverse translation of slopes.
Camera and light strategies both sample the normalized pupil. Their
density in pupil area cancels in the MIS ratios. Conditional on the pupil,
the map from one pixel of sensor area to directional density still uses
$f_x f_y/\\cos^3\\theta_\\mathrm{ray}$ with $f_x,f_y$ in pixels.
The shifted pixel filter, sensor borders and PSSMLT support are unchanged.
Wavelength reconnection uses the original ray origin and the shifted inverse
map. The primary implementation lives in
[film.cuh](../native/transport/film.cuh).
See [PBRT on projective cameras](https://www.pbr-book.org/4ed/Cameras_and_Film/Projective_Camera_Models)
and its [bidirectional algorithms](https://www.pbr-book.org/4ed/Light_Transport_III_Bidirectional_Methods/Bidirectional_Path_Tracing)
for background.

Motion and virtual depth use the first valid surface of a pixel, with
a direction-only fallback for sky. The guide kernel replays the original
sample index, including film jitter and the pupil. The previous camera
uses the same two pupil variates at its own angle and focus. This costs
one integer in the path loop instead of carrying a second ray across each
trace. Guides are approximations where many depths share a pixel.

Exposure is held fixed by averaging radiance over the normalized pupil.
The model omits mechanical vignetting, lens aberration, diffraction and
multi-element optics. Keep the entire pupil in one homogeneous medium.
Atmospheric tables use the captured eye. Live DLSS and the RGB view use
a pinhole. Scene-linear EXR is the reference. Denoisers can suppress small
highlights.

### Rain and snow through the lens

For each offline view the detector integrates a separate premultiplied
weather layer. [Pupil quadrature](../native/pupil.h) uses the same radius,
focus plane, rotation and squeeze as the path tracer. A disk uses 64 rays
per particle and a polygon uses 64 to 75, with equal counts per sector.
These samples do not consume the path tracer's random numbers. Each one
has its own camera origin, visibility, refraction and off-axis projection.
A flake on the focal plane has one position in every view.

Resolve optical depth to opacity at each pupil position **before**
averaging linear RGB and alpha. This lets the near edge of a window frame
hide part of a defocused streak. The ground and glass are reconstructed
separately, so the composite approximates their correlation with weather
within the pupil. A dense foreground silhouette, an extreme focus pull
or a very large pupil can expose that approximation or individual strata.
The pinhole path uses one view and needs no extra accumulation image.

[Cinema shutter sampling](#exposure-over-time) repeats the projection at
each recorded instant. With a moving simulation clock, streaks and spray
use only the time inside the current stratum. A weather track integrates
the change in elapsed simulation time between its boundaries. An
interpolated recording uses the clock rate between the two local keys
and follows the shortest change across midnight. A hold freezes the
streak. A stratum over 50 ms of simulation uses a 50 ms analytic kernel.
Use more temporal samples for fast time lapse. The interval assumes
locally constant velocity and one visibility decision per aperture point.
A photo, a zero-angle shutter or discrete playback without a weather
track keeps the original rain shutter.

Near the end of a simulated day the float clock steps by 7.8125 ms.
Cinema carries the missing fraction separately for the falling lattice,
wave phases, droplet field and spray without changing the recording format.

## Numerical checks

[The host-side geometry test](../tests/native/lens.cpp) covers disk and
polygon moments, squeezing, rotated cameras, a shifted gate and finite
solid-angle differences. [LensTest](../tests/LensTest.java) places a nine
pixel square at six blocks in front of a 72 by 48 camera. With a one-block
focus, a 180 mm sensor, f/1, six blades and 1.6 squeeze, the predicted
horizontal and vertical second moments are 29.98 and 15.88 square pixels.
The integrated signal is 81. The small quantization term in the moment
prediction is the variance of a unit-width uniform pixel.

| Estimator | Integrated signal | Horizontal | Vertical |
| --- | ---: | ---: | ---: |
| GPU path tracing | 82.03 | 30.39 | 15.93 |
| Embree path tracing | 81.95 | 29.75 | 16.02 |
| GPU branched path tracing | 82.24 | 30.46 | 16.01 |
| GPU bidirectional path tracing | 81.58 | 29.76 | 15.90 |
| Embree bidirectional path tracing | 80.21 | 30.12 | 15.96 |
| VCM | 81.02 | 30.03 | 15.71 |
| PPM | 81.02 | 30.03 | 15.71 |
| SPPM | 81.33 | 29.83 | 15.78 |
| PSSMLT | 80.56 | 29.77 | 15.94 |
| Adaptive | 80.81 | 30.00 | 15.88 |

For the in-focus square, pinhole and f/1 both produced 81.12. A foreground
strip in front of the source gave visibility 0.45332 compared with 0.45065
from an independent integral of the disk's horizontal marginal. A separate
diffuse patch isolates light tracing, which a directly visible source alone
cannot test. With jitter (+0.3125, −0.25), light tracing and direct lighting
gave second moments (29.96, 15.89) and (30.02, 15.79) respectively.
Use `-Dall=true` for these slower cases. Run
[FocusTrackTest](../tests/FocusTrackTest.java) to check interpolation,
job persistence and checkpoint signatures without a GPU.
