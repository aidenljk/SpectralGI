# Extending Spectral GI

## Choose a starting point

* Edit a local `graphics.sgi` for materials, light, weather and post-processing.
* Implement [frame and texture callbacks](#ship-a-fabric-extension) for game-driven effects.
* Implement [a spectral integrator for photos and films](ray-queries.md) to replace the sampling loop. The Java API
  exposes individual rays, probability densities, scattering and light evaluation. The photo queue
  and the command-line renderer can both run the [Prism Path example](../examples/prism-path/PrismPath.java).

## Try an effect

Copy [ribbons.sgi](../examples/packs/ribbons.sgi) to `config/spectralgi/graphics.sgi` in a test instance.
Enable the renderer, look north at night, and edit the colour. The renderer checks for changes roughly every
750 ms while rendering. Bad syntax leaves the last working version active and reports the line in the log.
Removing the file removes the override. A frozen reference image keeps its captured settings until unfrozen.
Use `-Dspectralgi.graphics=<path>` to select a different file.

A file edit that enables a new set of stages may require another OptiX
program. While it compiles, play can continue with the last successfully
presented file, the current camera and this frame's provider results. The
combined stages and any post image dependency must still match an already
available program. On the first load or with incompatible providers the
normal game renderer stays visible until tracing is ready. A directed
film holds its clock and records no waiting frames. Reference accumulation
uses only its requested program.

A provider and a local file may each fit but exceed the archive limit
when merged. In this case the UI and log report the error. The last
usable file is combined with the current providers if it still fits.
Otherwise only the providers remain active. Saving a smaller file or
reducing provider stages restores the requested combination.

A whole pack can be four lines long.

```ini
spectralgi 1
let upper = smoothstep(-.1,.32,dir.y)
sky = value + vec3(.002,.016,.008)*upper*smoothstep(.05,-.25,sun.y)
post = value*vec3(.98,1,1.02)
```

`sky` is evaluated when the environment is baked. The radiance can illuminate surfaces, reflect in water,
and reach a camera ray. `post` is a display transform. It does not change metering or the EXR radiance.
The [print](../examples/packs/print.sgi), [filament](../examples/packs/filament.sgi) and
[glacial](../examples/packs/glacial.sgi) packs demonstrate these differences.

For a portable test, run the following in a writable scratch directory. Replace the paths with your own.
`inspect` and `bake` can run without a Minecraft installation. Rendering uses the native dependencies of the mod.

```powershell
$jar = 'D:\SpectralGI\build\libs\spectralgi-0.6.0.jar'
$pack = 'D:\SpectralGI\examples\packs\filament.sgi'
$main = 'dev.spectralgi.Headless'
java -cp $jar $main inspect lamp.sgscene
java -cp $jar $main bake lamp.sgscene warm.sgscene --pack $pack
java --enable-native-access=ALL-UNNAMED -cp $jar $main preview warm.sgscene warm.png --size 1280x720 --frames 128
java --enable-native-access=ALL-UNNAMED -cp $jar $main photo warm.sgscene still --integrator path --samples 512 --size 1280x720 --denoiser none
```

A capture stores the compiled program, the edited environment and the material maps. `--pack none` clears the
program when baking, previewing or rendering a photo. It cannot reconstruct an earlier atlas or earlier environment values.
Photo jobs write `spectralgi/renders/<name>`. Choose a fresh output name for each run.
`inspect` also lists the pigment and leaf profiles stored on the captured
quads. These counts precede any shader edits and texel masks.

For a linear copy of a reconstructed **still**, give `preview` two new output names.

```powershell
java --enable-native-access=ALL-UNNAMED -cp $jar $main preview warm.sgscene preview.png --transport spectral --sampling balanced --dlss quality --size 1600x900 --frames 180 --linear preview.exr
```

The EXR contains signed scene-linear RGB floats at the output resolution. It is the
colour buffer after the active reconstruction filter and any native terrain fog,
before display exposure, bloom, visible rain and snow, the program's post stage and
the GL composite. Reconstruction can reject rare paths, smooth detail or limit HDR
peaks. Use a photo job for convergence measurements. The EXR stores no meter or
lens settings. For comparisons, use the gain printed by the same preview and
supply the camera with `develop --view`.

A Java render-thread consumer can call
`NativeBridge.readReconstructed(directBuffer, width, height)` immediately
after a successful live render. Supply at least 12 bytes per output pixel, in
a writable direct buffer. The function leaves the cursor untouched and fills
native-order RGB triplets from the bottom row up, starting at the current
position. The module decodes the detector transform, reverses the NGX
scanline order and removes pre-exposure. A read synchronizes the stream.
There is no readback or extra device image until explicitly requested.
A reset, failed frame or incompatible DLSS resize invalidates the previous
source. The existing `readLinear` diagnostic still returns the classic
pre-denoiser RGBA buffer and rejects DLSS frames.

For a moved camera or an old recording, check the saved medium and submerged flag
before rendering. An optional six-ray probe uses OptiX and can find the local water tint.

```powershell
java --enable-native-access=ALL-UNNAMED -cp $jar $main inspect reef.sgscene --camera-medium probe
java -cp $jar $main bake reef.sgscene submerged.sgscene --camera-medium 0x43d5ee03
```

By default, the recorded medium is preserved. Add `--camera-medium` to `preview`,
`photo` or `bake` to set it. Use `air`, `water` (reference water), a packed material
`0xRRGGBBKK` (kind 01 glass, 02 stained glass, 03 water, 06 ice), or `probe` for
the geometry estimate. Vote results can be wrong near open or nested boundaries.
The edit sets the medium and underwater flag together. A film made with different
settings cannot be resumed. Cinema follows the tracked eye each frame.

To add a physical layer to a camera use
`Environment.from(c).heightFog(new HeightFog(.008f,64,4,.65f)).snapshot()`.
Pass null or zero extinction to remove the layer. A pre-existing local
precipitation field, boat history and graphics program survive the edit.
Both live walks include fog in scattered paths, shadow segments and
specular reflections. The layer also follows the camera into a capture.
A positive job density replaces all four captured values. Zero in the
job settings inherits the recorded layer. Use `--height-fog off` to clear
it explicitly. The same option accepts the four coefficients in `bake`,
`preview` and `sequence`.

A [FogVolume](../src/main/java/dev/spectralgi/api/FogVolume.java) is an
ellipsoid of fine droplets with a smooth boundary. For a plume above a hot
spring, put the base at the water surface. To preserve other providers'
volumes, append to a copy of the list. There are 128 slots per camera.

```java
var puffs = new java.util.ArrayList<>(env.fogVolumes());
if (puffs.size() < FogVolume.LIMIT) {
    puffs.add(new FogVolume((float)(x-frame.originX()), (float)y, (float)(z-frame.originZ()),
            2.4f, .9f, 1.6f, .08f));
    env.fogVolumes(puffs);
}
```

The centre coefficient is in inverse blocks. At a fractional ellipsoid
radius `r` the scattering coefficient falls as `(1-r²)²`. A full chord
through the centre along a principal axis of radius `a` has optical
depth `16 a extinction / 15`. Overlapping volumes add optical depth.
For a veil that transmits 75% of a direct beam along a two-block
diameter, choose a peak of about 0.27. Scattered light from the sky,
lamps and other directions can make the veil itself brighter.

Use world X/Z for the CLI. `--fog-volumes "4,63.5,9,2.4,.9,1.6,.08|6,64,9,2,1,2,.04"`
replaces this list in `preview`, `photo`, `bake`, `sequence` or `cinema`.
Each group contains a world centre, three radii and peak extinction per block.
`--fog-volumes off` removes just the authored puffs. It leaves waterfall spray,
haze and height fog alone. Omit the option to follow the captured list.

The [Spring Mist example](../examples/spring-mist/SpringMist.java)
builds with `python tools/build-example.py spring-mist`. Add the example
jar alongside Spectral GI in a test instance. Set the JVM option
`-Dspectralgi.spring=4,63,9` to anchor it in the Overworld. It defaults to
(0, 63, 0). The nine puffs are driven by world time, so a paused world
holds the plume. The example needs no chunk callbacks or game classes.

### Air in water

[BubbleField](../src/main/java/dev/spectralgi/api/BubbleField.java)
contains the gains on waterfall impacts and moving hulls, followed by
up to 128 authored ellipsoids. The two gains range from 0 to 4. Each
ellipsoid uses the same units and centre convention as a fog volume.
Here a frame callback adds an underwater source without changing
the existing gains, air fog or water tint.

```java
var air = env.bubbles();
var clouds = new java.util.ArrayList<>(air.volumes());
if (clouds.size() < FogVolume.LIMIT) {
    clouds.add(new FogVolume((float)(x-frame.originX()), (float)y, (float)(z-frame.originZ()),
                              .85f, 1.3f, .75f, .8f));
    env.bubbles(air.withVolumes(clouds));
}
```

Call `env.bubbles(new BubbleField(1, .5f, air.volumes()))` to change
both automatic gains and preserve the authored list. Pass
`BubbleField.NONE` to clear the field. With volumes enabled, the
[underwater model](water.md#submerged-air) acts only in liquid water.
Use a stable list order during a shutter interval so interpolation
matches the same volumes across scene origins.

`--bubbles 1,.5` selects both gains. `--bubbles off` clears them.
`--bubble-volumes "4,61.5,9,.85,1.3,.75,.8"` replaces the authored
list in world coordinates. Separate multiple records with `|` or use
`--bubble-volumes off` to clear the list. Omitting either option keeps
that part of the scene. In a film use `set bubbles 1,.5` and
`set bubbleVolumes 4,61.5,9,.85,1.3,.75,.8`.

### Height fog and water turbidity

Both `photo` and `cinema` take `--height-fog density,baseY,falloff,g`
and `--water-turbidity value`. Quote the comma-separated argument in
PowerShell. For example, add `--height-fog "0.025,63,6,0.65" --water-turbidity 0.018`
to the photo command above for a low layer over the sea. The parameters
also reach the Java integrator. Keep the same settings when resuming.
The live `preview --fog` option controls a display distance.
See [participating media](ray-queries.md#participating-media) for units.

With **Photo horizon** enabled, a new above-water sky capture includes directional coverage.
For a previously captured landscape, pass `--landscape fit` to `photo` or `preview`. To save
a separate copy, run `java -cp $jar $main bake high.sgscene fitted.sgscene --landscape fit`.
The fit requires the saved terrain proxies. It never requests new chunks. Use `--landscape off`
to inspect the original mesh edge. Omitting this option keeps the recorded camera settings.
In Java, `scene.fitLandscape()` updates the camera after moving the eye or cropping a still.
`Environment.landscape(float...)` supplies custom ranges at 15° intervals from +X towards +Z.
The fade applies only to the camera measurement. See [ray queries](ray-queries.md).

### Match live lighting distances

Game snapshots now carry `SceneSnapshot.LiveTiers`. Version 5 appends
the distance at which shorter paths start, the far bounce count,
the coverage transition width and the light selection radius. Versions
1 through 4 reproduce the earlier preview defaults (no far tier, three
far bounces, zero band, 48-block light radius). Saving a scene with
those defaults and no captured display keeps the older encoding.
Readers must support the version written by the capture tool.

Version 6 adds [live presentation](live-spectrum.md#replaying-the-game-display)
after the distance settings. The optional `SceneSnapshot.liveDisplay`
records the base view, including the effective terrain fog. Old scenes
have no such record. `readView` validates it even when geometry is skipped.
A camera track can move a recorded base through different biomes. The
display record alone cannot predict future game fog along that track.

`preview` and `sequence` take the recorded distances unless overridden.
To replay a legacy capture of a view tracing ten chunks and tracing
full paths in the first five, append
`--light-range 176 --tier-distance 80 --far-bounces 3 --coverage-band 16`.
The preview prints the active face count. Keep the captured terrain
large enough for the requested range. The current two-level grid
supports a light radius from 48 to 240 blocks. Offline photography has
no such cut and ignores all four live settings.

### Play a recorded atmosphere

[WeatherTrack](../src/main/java/dev/spectralgi/api/WeatherTrack.java) can be
sampled in any order. Use the initial camera once when loading the track. Pass the
actual recorded camera at each time to preserve changes in the graphics program,
material switches, lightning, nearby water events and pose. For a still, pass the
same initial camera at every time.

```java
var track = WeatherTrack.load(Path.of("weather.txt"), first);
float[] view = track.apply(frameIndex / 24.0, recorded);
```

For independent channels put `channels sun night` above the keys.
Supply the two clocks and wind as usual, then solar azimuth and
elevation, daylight and moon, star and aurora strengths. The shot
retains the source precipitation field and the other unselected
groups. [Polar night](../examples/weather/polar-night.txt) holds the
clock at eight seconds while the light changes.

Keep the track in UTF-8 under 1 MiB. [Key format and examples](camera.md#weather-tracks)
cover absolute output time, simulation time, turns and holds. A scene with no
track replays its original recorded atmosphere. The API is independent of the
game client. If using a custom clock live, set `Environment.cloudDisplacement(x,z)`
in blocks after setting `wind(radians, speed)`. Calling `cloudTravel(distance)`
instead ties displacement to the current heading.

Use `--convection on|off` to evolve cloud density or translate a fixed field and
`--subsurface 0..1` for the spatial scattering weight (0 keeps reflection local,
1 uses each material's configured mixture). These switches and the display, pack,
droplet radius and whitecap controls apply to `bake`, `preview`, `sequence`,
`photo` and `cinema`. The feature switches, including precipitation and wet
surfaces, still come from the capture.

### Continue a headless film

A path-traced preview can become a longer render without tracing the same samples again.
For example, keep the accumulation after 64 samples, then take the total to 512 in a second directory.

```powershell
$opts = @('--integrator','path','--size','1280x720','--pack',$pack,'--seed','52')
java --enable-native-access=ALL-UNNAMED -cp $jar $main photo lamp.sgscene quick @opts --samples 64 --keep-film on
java --enable-native-access=ALL-UNNAMED -cp $jar $main photo lamp.sgscene long @opts --samples 512 --resume-from spectralgi/renders/quick/checkpoint.bin
```

The source checkpoint remains intact. Explicit continuation verifies the entire compressed record,
scene, effective camera (including any pack override), dimensions, sampling settings and estimator
revision. A failed check or a smaller requested budget stops the command before it creates the output
directory. Checkpoint v4 includes the first-pass depth plane, both film moments, denoiser guides and
the CPU and GPU sampling counters. Earlier checkpoints need a fresh render. Scene files still load
from versions 1 through 4.

The GPU path tracer can resume exactly on the same build and device. CPU batches add their sums in
a different floating-point order. Adaptive retrains its guides. Device changes preserve the already
accumulated samples and separate random streams. SPPM and MLT also depend on evolving state beyond
the film, so the two checkpoint options are unavailable for those integrators.

## Combining packs

Run the compiler directly with Java 21 or newer. This command only reads
local pack sources. It needs neither Minecraft nor an NVIDIA device.

```powershell
$jar = "build/libs/spectralgi-0.6.0.jar"
java -cp $jar dev.spectralgi.Headless pack examples/packs/blue-hour.sgi
java -cp $jar dev.spectralgi.Headless pack examples/packs/temper.sgi examples/packs/timber.sgi examples/packs/blue-hour.sgi --write studio.sgi
```

`--write` must come last and requires a new filename. The tool checks
the whole combination before writing a readable single file. Omit
`--write` to check only. It reports the combined storage, spectral
and image requirements, and each stage's instruction, temporary and
table usage. `graphics_sha256` identifies the compiled program. Compare
the hash with the rendered photo's `render.txt` to check for additional
provider or recording stages. Comments and local names are outside the
hash. In Java use `usage()`, `wordCount()` and `fingerprint()`.

To combine packs by hand, paste complete programs into one UTF-8 file and put `---` on a line
between them. Keep each `spectralgi 1` header. The [blue hour
example](../examples/packs/blue-hour.sgi) gives a bright lantern a
gradual shoulder and then cools the corners of the frame.

```ini
spectralgi 1
let gain = .85
post = value * gain
---
spectralgi 1
let gain = vec3(1.07,1,.98)
post = value * gain
```

Each section has its own bindings. Stages declared only once survive
unchanged. At each shared stage, the later expression reads the earlier
result as `value`. Here the two multipliers act in order. Omitting
`value` replaces the previous expression for that stage. This also
works for the shader stages used by photos and the live wavelength walk.

The compiler substitutes expressions at each use of `value`. The
combined instructions and curve tables must fit the ordinary limits.
The renderer applies physical bounds after evaluating the linked
expression. Other stage inputs retain their original meaning. In
particular, `tap(uv)` samples the original input image. Multiple sections
do not allocate intermediate image buffers. A syntax or size error
rejects the whole file and preserves the last working hot reload.

In Java, `first.andThen(second)` has the same semantics.
`first.overlay(second)` still replaces whole stages. The ordering
and precedence of provider packs and the local file are unchanged.
A saved scene contains the resulting ordinary program, so workers
need neither the input files nor a new scene format.

## Expressions

Save UTF-8 text up to 64 KiB. The header is `spectralgi 1`. Each following line is a comment beginning with
`#`, a binding `let name = expression` or a single stage assignment. Use lowercase identifiers and decimal
numbers. Bindings expand at their use, in declaration order. `value` always refers to the input of the current
stage. Assigning a stage twice in one section is an error. A stage cannot read other stages by name.

All values have three components. A scalar literal broadcasts to all three. Use `vec3(a,b,c)` for the first
component of each argument, `.x` or `.r` to broadcast one channel and `.bgr` for a reorder. Arithmetic is
component-wise with parentheses, unary minus, `+ - * /`, and `pi`. Trigonometric functions use radians.
One stage has a budget of 80 instructions after expansion and eight live stack entries.
If an expression runs out of stack space, the compiler may evaluate the more complex argument
first in a sum, product, `min`, `max` or `dot`. It can also reorder `vec3` arguments and insert
a swizzle to restore their channels. That costs one extra instruction. Parentheses and the order
of subtraction, division and other asymmetric operations stay intact. Expressions that already
fit keep their original encoding.
A vector with three numeric literals, such as `vec3(.1,.32,-.7)`, costs one instruction.
A vector of computed expressions also needs its arguments and the constructor.
All stages together have 2,016 four-float words, including one program header and one header per
active stage. This limit also applies to overlays. The Java compiler
and native reader both check bounds, input legality, operands and the final result count.

| Operations | Purpose |
| --- | --- |
| `sin cos abs sqrt exp log floor fract saturate` | Component-wise math. Saturate clamps to [0,1]. |
| `length normalize dot cross luma` | Vector operations and linear RGB luminance |
| `min max pow step clamp smoothstep mix` | `step(edge,x)`, `clamp(x,low,high)`, `smoothstep(a,b,x)` and `mix(a,b,t)` follow shader conventions. Descending ramps are allowed. |
| `curve(x,start,spacing,a,b,...)` | Linear interpolation per component on a uniform grid, zero outside. See [tabulated spectra](#tabulated-spectra). |
| `noise(p)` | Smooth lattice value noise in three dimensions |
| `blackbody(kelvin)` | [Planck radiance](https://www.pbr-book.org/4ed/Radiometry%2C_Spectra%2C_and_Color/Light_Emission) at `lambda` relative to 560 nm. Positive temperatures are clamped to 1000–50000 K. Available in `spectrum`, `illuminant`, `sensor`, `sky_bands` and `wavelength`. |

Each instruction's result is bounded to ±10⁷. Division by a near-zero denominator returns zero. The square
root clamps its argument to zero from below. Negative bases of `pow` accept integer exponents. Negative
bases with non-integer exponents return zero. Program data cannot contain loops, external calls or file IO.
A Fabric extension runs ordinary Java code and must be trusted separately.

## Stages and units

Shared inputs are `time` in seconds, direction toward the sun `sun`, `daylight`, `rain`, `thunder`,
accumulated `wetness` and XZ velocity `wind` in blocks per second. Positions use +Y up. The renderer works
in linear light. Scalar outputs read the first component. Stages omitted from a pack retain their defaults.

| Stage | Local inputs | Meaning of `value` and result |
| --- | --- | --- |
| `sky` | `dir` | Outgoing view direction and incident environment RGB after the procedural atmosphere and clouds. HDRI overrides the dome. |
| `cloud` | `uv` | Advected weather field `vec3(moisture,convection,water content)` |
| `airglow` | `dir` | Additional upper-hemisphere RGB radiance behind clouds. With `sky_bands` it supplies three source weights. Initially zero. |
| `sky_bands` | `lambda` | Three independent spectral radiances per unit source weight. Initially one. Activates wavelength transport. |
| `key` | `dir` | Integrated RGB strength of the active sun or moon disc before the local cloud shadow |
| `tag` | Untagged material | Local parameter initially zero, rounded to an integer in [0,255] and carried by the hit |
| `albedo` | Material | Dry diffuse reflectance for nonmetals, limited to 0.90 per channel |
| `pigment` | Material | Diffuse reference code 0–31. Zero uses the generic fit. Affects spectral transport. |
| `reflectance` | `lambda tag albedo roughness leaf metal metal_id` | Intrinsic diffuse reflectance, clamped to [0,1] per wavelength |
| `roughness` | Material | Perceptual roughness in [0.045,1]. Microfacet alpha is its square. |
| `grain` | Material | Fraction of diffuse return and the U,V components of the [wood fibre axis](materials.md#wood-grain). |
| `sheen` | Material | Fraction covered in [upright fibres](materials.md#wool-carpet-and-pile), from 0 to 1. |
| `frost` | `position normal uv source albedo` | Glass or ice perceptual roughness in [0,1]. Zero is exactly smooth. |
| `rain_film` | Material, `source` | Wet substrate, surface film and pooling. See [Weather stages](#weather-stages). |
| `snow` | Material, `source` | Powder mass, roughness and relief on exposed receivers. See [Weather stages](#weather-stages). |
| `precipitation` | `position dir source` | Linear particle radiance before the window filter |
| `streak` | `position dir source` | Particle optical depth, projected radius and motion blur multipliers |
| `glass_water` | `position normal uv source albedo` | Local outer water normal slopes and a presence mask on polished vertical glass. See [Window films](#window-films). |
| `normal` | Material | World-space shading normal. Only normals above the geometric surface are accepted. |
| `f0` | Material | Normal-incidence reflectance of a dielectric. Measured conductors retain their own optical constants. |
| `emission` | `uv` | Emitted RGB radiance at an existing emitting texel. To classify new lights see the atlas callback. |
| `bsdf` | Scattering | Scalar multiplier in [0,1], initially 1 |
| `spectrum` | Scattering, `lambda` | Additional per-wavelength multiplier in [0,1], initially 1 |
| `anisotropy` | Metal | World-space brush vector, initially zero. Projected length controls the stretch. |
| `conductor` | Optical | `vec3(n,k,tint)` for the substrate. The complex index uses positive extinction. |
| `film` | Optical | `vec3(thickness,index,coverage)` of a transparent layer over metal. Defaults to `vec3(0,1.46,1)`. |
| `wavelength` | `lambda` | Nonnegative sampling importance. The default weight is 1. See the packet rules below. |
| `sensor` | `lambda` | CIE XYZ response of the observer, bounded to [0,16] for each component |
| `illuminant` | `dir lambda source albedo position normal` | Light spectrum per unit input RGB luminance. See below. |
| `water` | `lambda` | `vec3(absorption,scattering,0)` in inverse blocks. Preserves the component ratio in [water optics](water.md#water-optics). Scattering remains zero when volumes are disabled. |
| `phase` | — | Override water optics with a Henyey–Greenstein lobe. Mean cosine g in [−0.98,0.98], initially 0.8 |
| `index` | `lambda` | Refractive indices `vec3(water,glass,ice)` in [1.00001,4]. Non-dispersive interfaces use 550 nm. |
| `proposal` | Scattering | Glossy selection probability, clamped to [0.02,0.98] when both lobes can be sampled |
| `lights` | — | Relative sampling weights `vec3(key,sky,lamps)`. Disabled strategies stay disabled. |
| `roulette` | `depth throughput` | Continuation probability at a roulette event. Positive paths retain probability in [0.05,0.98]. |
| `post` | `uv texel tap(uv) view_ray underwater moonlight water_path` | Display-linear RGB before transfer encoding. UV refers to pixel centres. |

`view_ray` is the unit world direction from the pinhole camera through
the centre of the output pixel, without jitter or lens sampling.
`underwater` is one for a submerged camera and zero in air. It describes
the eye, including when a ray looks through a window. `moonlight` is the
recorded lunar light strength after phase and weather scaling. None of
these inputs requires a G-buffer or a second traversal. The same
expressions work during PNG development and with live upscaling.

`water_path` is optional. Reading it requests a separate, single-channel
guide. A pinhole ray follows up to four smooth transmissions, including
windows, and measures the first liquid segment in blocks, capped at 64.
The trace stops at opaque objects or a Fresnel reflectance of at least
one half. It follows the displaced water surface but ignores dispersion,
surface roughness, lens blur and indirect light. It therefore cannot
identify every water contribution in a reflection or a defocused pixel.
The tracing and storage cost applies only to programs that use this input.

* Zero means the probe found no liquid segment.
* A positive value describes geometric length. It does not measure optical depth.
* A negative value (currently −1) means that no guide was supplied during
  development. Preserve the original display value in this case.

See [tidal-camera.sgi](../examples/packs/tidal-camera.sgi) for partial
underwater white balance and a separate adjustment to short liquid paths
viewed from air. Dry cyan paint stays unchanged. The raw film retains
its original color. See [water optics](water.md#water-optics) for changes
that act on the transported radiance.

The `tag` stage sees `position normal albedo roughness metal metal_id leaf uv`. X and Z wrap every 4096
blocks to retain precision far from the origin. UV addresses the atlas. The dry material stages see the
same original dry material plus the computed `tag`, regardless of declaration order. Scattering inputs are
`albedo roughness metal metal_id tag leaf angle`. The first two components
of `angle` contain the ordered absolute incident and exit cosines. The third is the cosine with the
half-vector. For `proposal` only the incident direction is known. Both primary cosines then equal its cosine
and the third is zero. Restricting the direction inputs preserves reciprocity for the attenuation stages.

`lambda` is a sampled wavelength in nm on [360,830). Spectral stages use continuous transport even during
interactive viewing. A light's `source` is a one-hot vector in key, environment, lamp order. Here `albedo`
is its input RGB divided by its maximum channel. The result is multiplied by the input luminance once.
The unit vector `dir` points from the receiver towards the source, just as in `sky`.
This convention is also used on paths launched from a light. At a dispersive camera
reconnection each wavelength uses its own incident direction. An angular spectrum
can select part of an aurora, a solar limb or one side of a luminaire. See
[oxygen bands](../examples/packs/oxygen-bands.sgi) for a night-sky example.
Its green and red line centres come from the [NASA report on auroral emissions, Table 3.1](https://ntrs.nasa.gov/api/citations/19850013540/downloads/19850013540.pdf#page=61)
and [Godbole et al. (2022)](https://ntrs.nasa.gov/citations/20230001225). The example broadens
the lines to a 4 nm 1/e half-width for sampling. Intensities, altitude mix and curtain shape are artistic.

For a lamp, `position` is the point on its emitting triangle, in the same
coordinates as the material stages. X and Z repeat every 4096 blocks. Y is
the world height. `normal` is the geometric unit normal of the triangle
before shading. Both vectors are zero for the key and environment. Use
`source.z` to restrict a change to lamps. Keep hard cutoffs away from the
exact plane height when two ray paths can round to opposite sides.

[Quay lights](../examples/packs/quay.sgi) assigns alternating rows of
identical lanterns different Planck spectra. Place one row at Z = 6 and
another at Z = 9. Each row is eight blocks wide and repeats every 16.
The example scales the two spectra to approximately unit CIE Y before
reducing emission from the upward-facing cap. It leaves the sampling
weights of the lamp faces unchanged. The same unshifted point is used
by camera hits, direct samples, emitted paths and ray queries. The
`emission` stage still operates on the RGB texel first.

A zero-power source stays off. A flat white input has unit `value`. For a narrow green lamp use

```ini
spectralgi 1
illuminant = mix(value,exp(-pow((lambda-535)/19,2)),source.z)
```

This changes the source before integration, including a camera hit, next-event estimation, light paths
and photons. The intensity at 535 nm is preserved for a white lamp. The integrated power decreases with
bandwidth. The raw linear film can contain negative RGB components for saturated monochromatic light.

The [three-band white](../examples/packs/three-band.sgi) example changes
spectral composition while preserving the response to a white surface.
See [two white lights](colour.md#two-white-lights) for calibration and a
comparison using the material catalogue.

### A light behind clouds

Use `airglow` to add a luminous curtain to the procedural sky. The existing
atmosphere, finite aerial perspective, solar spectrum and rain remain active.
HDRI uses a separate dome. This example creates a green arc after dusk.

```text
spectralgi 1
let night = smoothstep(0,-.20,sun.y)
let height = .17+.31*noise(4*dir+time*.018)
airglow = night*exp(-abs(dir.y-height)*12)*vec3(.001,.008,.004)
```

For a spectrometer, replace the last line with two stages and an optional
wavelength proposal. Each component of `airglow` weights the corresponding
component of `sky_bands`. The radiance is their dot product at the actual
path wavelength, attenuated once by the cloud deck. A camera ray, a lamp
connection from the sky and a reflection see the same source.

```text
airglow = night*exp(-abs(dir.y-height)*12)*vec3(.018,.075,.009)
let red = exp(-pow((lambda-630)/3.2,2))
let green = exp(-pow((lambda-557.7)/3.2,2))
let violet = exp(-pow((lambda-427.8)/3.2,2))
sky_bands = vec3(red,green,violet)
wavelength = .8*red + green + .25*violet
```

[The complete pack](../examples/packs/auroral-lines.sgi) varies the three
heights separately. The centres follow [auroral oxygen and ionised nitrogen
observations](https://angeo.copernicus.org/articles/39/849/2021/). Widths,
strengths, heights, the broad 475 nm shoulder and movement are artistic. Physical lines this narrow
need many samples. Broader profiles and a matching `wavelength` expression
improve the preview. The proposal does not scale the light.

[Polar arc](../examples/packs/polar-arc.sgi) connects four stages in one
file. Change the arc and strands in `airglow`, the line centres in
`sky_bands`, the corresponding sampling peaks in `wavelength`, and the
shadow tint in `post`. The 478 nm shoulder and its colour are artistic.
The constant `.16` in `wavelength` gives more samples to broad spectra
between the peaks. It helped the dark leaves and water in the lake shot.
Changing this constant redistributes samples without changing the source.
For a clear view with the star catalogue, start with a physical sky at
night and `--stellar-sky on --night 2.45,0 --pack examples/packs/polar-arc.sgi`.
The second night control sets the built-in curtain independently. Keep it
at zero to see the programmed curtain alone. A [night track](../examples/weather/polar-night.txt)
can fade the built-in layer in and out while the pack follows simulation time.

For constellations, set `environment.stellarSky(true).night(1, 0)` in an
environment callback. See [starlight](daylight.md#starlight) for the coordinate system.
The `sky` stage receives a filtered version of these stars in its input, so
it can tint or remove them. Prefer additive `airglow` to retain the analytic
stellar profiles in reflections and at high resolution.

Use `environment.moonPhase(0)` for a full moon or choose another night
from [the lunar cycle](daylight.md#lunar-phases). The return value of
`environment.moonPhase()` is −1 for an old uniform disc. Pass −1 to
restore it. `environment.sun(x,y,z,day,moon)` sets the total night beam
independently of the disc profile. A new moon turns that beam off. The
`key` stage can still supply a replacement. The data travels with the
environment through captures, recordings and headless replay.

Both stage outputs are limited componentwise to [0,10000]. With `sky_bands`
alone the weights are all one. Without `sky_bands` the angular output is
interpreted directly as linear RGB. If combined with `sky`, emission is
added to its result. Only the emission term receives the cloud mask at
this point. The optional `illuminant` stage is applied to the total source.

The spectral version stores three full-precision coefficients per upper
dome texel, about 6.75 MiB live or 48 MiB for photos. CPU workers receive the
same coefficients. The renderer also computes a positive RGB estimate
for guides and direction sampling, alongside signed display primaries.
A static spectrum uses a 1/32 nm grid, refining to 1/256 nm when interleaved
estimates disagree or an entire basis is dark. Animated spectra use a
quarter-nanometre grid for the proposal.

In Balanced and Fast, the live camera can resolve unobstructed sky pixels
from the signed primaries when all three static bases pass the grid check.
Custom sensors and illuminants disable this shortcut. The check is empirical.
A very narrow peak between grid nodes can be missed by the preview or
proposal. Use Full to check it. Spectral bounces and photos always evaluate
the source at the sampled wavelengths.

### Volumetric clouds

`cloud` controls the volume before lighting. It requires the procedural sky and volumetric clouds
to be enabled. An HDRI still has priority. The weather chart repeats over 1024 blocks multiplied by
the horizontal cloud scale. `uv.x` follows world X and `uv.y` follows world Z, after subtracting
the integrated wind displacement. The third component is zero. Use periodic expressions for both
axes. The chart moves with the air automatically. Only use `time` to change the weather itself.

`value.x` controls local moisture. Zero always clears the column. `value.y` controls the height
available to rising air within the configured thickness. `value.z` scales the density of suspended
water. All three channels are clamped to [0,1]. The wind still shears the volume, so a tower can lean
over a clear column. The ground shadow, reflections and finite views through the bank use this same
chart. For an annular clearing see [cloud-eye.sgi](../examples/packs/cloud-eye.sgi).
[veil.sgi](../examples/packs/veil.sgi) paints thin, wind-borne streaks. Pair it with
`--cloud-ice 0.5` to test a halo without replacing the atmosphere.

The renderer evaluates the program on a 256 by 256 grid. It filters the repeating chart in hardware
on the GPU and uses the matching quantized interpolation weights on CPU workers. Changes to the
weather or an input the expression reads invalidate the chart. Changing the camera alone does not.
The sky bake uses a multi-order lighting approximation and a separate optical depth march towards
the primary light. It does not simulate atmospheric dynamics from first principles.

### Surface finishes and pigment selection

`sheen` edits the dry pile coverage before wetting and film formation.
It accepts non-metallic, opaque and plain cutout surfaces with no diffuse transmission.
To fade wool without affecting other materials use `sheen = .5 * value`.
To tag a quad during scene construction use `MaterialTexture.withSheen(word, fraction)`.
`MaterialTexture.sheen(word)` reads the stored fraction. `RayBatch.Result.sheen()`
reports the fraction after shader and rain edits. Immersion suppresses the pile in the BSDF.
The stage works in both live modes and offline.

With rough diffuse enabled, `grain` edits opaque dielectric substrates without a pile layer.
Its output is `vec3(fraction, U, V)`. The last two values weight unit vectors
along the sprite axes. For example, `grain=vec3(.25*step(5,tag),0,1)`
gives tags 5 and above a vertical fibre response. `grain=0` disables it.
Zero-length axes or degenerate UVs disable the cone. A positive pile takes
precedence. [The example](../examples/packs/timber.sgi) varies the
orientation of existing wood without tagging additional blocks.

Use `MaterialTexture.withGrain(word, MaterialTexture.GrainAxis.U, .2f)`
in a quad provider. Read it with `MaterialTexture.grain` and
`MaterialTexture.grainAxis`. After material edits, `RayBatch.Result.grain()`
and `grainAxis()` expose the fraction and world-space axis before projection
onto the local shading plane. The sign of the axis has no effect.

`pigment` selects a [USGS reflectance](colour.md) before spectral scattering.
The input `value` is the current catalogue code carried by the quad.
The first output component is clamped to [0,31] and rounded. Zero selects a
generic sigmoid. The stage can change a solid, cutout or diffusion profile,
including an old scene. It cannot replace metal, emission or transmission
filter parameters. Installing the stage activates the live spectral walk.
It has no wavelength or direction input, so a path sees one consistent
material identification at each point.

```ini
spectralgi 1
# For a scene that already uses material tag 17, select lazurite there.
pigment = mix(value, 17, 1-step(.5, abs(tag-17)))
```

[Autumn](../examples/packs/autumn.sgi) alternates fresh and dry oak.
Use the [catalogue](../src/main/resources/assets/spectralgi/pigments.txt)
for numeric IDs. The fit preserves the source colour under equal energy.
To change the albedo itself, edit `albedo` as well.

### Tabulated spectra

`curve(x,start,spacing,a,b,...)` accepts an expression for `x`. The remaining
arguments are decimal literals. For ordinates `a,b,...` at `start`,
`start + spacing` and so on, interpolate linearly including the first and
last samples. Return zero beyond the measured interval. Spacing must be
at least 1e-12. A curve has at least two samples. The lookup costs one
instruction in addition to the expression for `x`. Every four samples,
including a final partial group, use one additional archive word. A `let`
binding expands at every use. The maximum is 8,048 ordinates for a single
lookup with a one-instruction argument in an otherwise empty program.

```ini
spectralgi 1
# Illustrative reflectance with values at 360, 460, 560, 660, 760 and 860 nm.
let paint = curve(lambda,360,100,.04,.08,.34,.61,.64,.60)
reflectance = mix(paint,value,step(.5,abs(tag-17)))
```

The incoming `value` is the texel's fitted diffuse reflectance including
the selected pigment. The result enters the diffuse substrate before
dielectric Fresnel and multiple scattering. It can add diffuse colour to a
black texel. To tint a surface while retaining texture, multiply `value`
by a curve. Pure interfaces, conductors and procedural light sources have
no editable diffuse lobe. At a spatial diffusion event the entry and exit
tags must agree to keep their tag. Otherwise the mixed material has tag
zero. For a multiplier on the entire BSDF use `spectrum`. To route by
position or UV, classify the hit in `tag` first.

The same lookup works in post, weather, sensor and sampling stages. The
[examples and converter](colour.md#measured-light-and-paint) include CIE
reference lamps and a way to use a measured CSV.

### Brushed metal

`anisotropy` runs on conductors and sees `albedo roughness metal metal_id leaf tag`.
Here `albedo` is normal-incidence reflectance. The result is clamped componentwise to
[-1,1]. Its projection onto the shading plane points along the brush marks. The highlight
stretches across them. Projected lengths of one and above give maximum strength. A
parallel normal or a zero vector gives an isotropic surface. The axis remains fixed when
the transport direction reverses. A tag lets the material map choose an axis per texel.

```text
spectralgi 1
# Change the grain every two blocks on a horizontal floor.
tag = floor(fract(position.x*.25)*2)
anisotropy = mix(vec3(.86,0,0), vec3(0,0,.86), tag)
```

This stage works with RGB and spectral transport. It also combines with a measured
substrate or an interference film. See [materials](materials.md#brushed-conductors)
for the lobe widths and the directional energy correction.

### Thin films and detectors

`metal` is zero or one. `metal_id` is 0 for a dielectric, 230–237 for Fe, Au, Al, Cr, Cu, Pb, Pt and Ag,
in that order, or 255 for an artistic metal specified by its RGB normal-incidence reflectance.
Both optical stages run only on metals. They see `lambda tag roughness metal metal_id leaf albedo`.
Here `albedo` contains the RGB normal-incidence reflectance. In the material and scattering stages
it is the diffuse colour, which is zero on a metal.

For a coating on iron, save a thickness in the material tag. A hit carries this parameter to the
spectral evaluation at both ends of a connection. Neither the layer nor the substrate can depend
on the arbitrary ordering of the two path directions.

```ini
spectralgi 1
let iron = 1-step(.1,abs(metal_id-230))
tag = iron * (55 + 185*noise(position*.55))
film = vec3(tag,2.25+33000/(lambda*lambda),.94)
```

[Temper](../examples/packs/temper.sgi) also adjusts the finish. These example optical constants
are illustrative. The default substrate uses [measured spectra](../tools/materials/README.md)
or an inferred index for artistic metals. `conductor` clamps n to [0.0001,32768], k to [0,32768]
and tint to [0,1]. A coating uses 0–2000 nm thickness, real index 1–4 and coverage 0–1. Zero
thickness or zero coverage removes the layer. Coverage mixes the bare and coated responses.

[Sensor](../examples/packs/sensor.sgi) applies a narrow rejection band during spectral readout.
The observer retains the renderer's reference white normalization. It scales the recorded image,
including EXRs, without renormalizing total sensitivity or changing the source. A uniform response
scale may disappear under auto exposure. Use a fixed exposure or compare linear images.
The RGB weather overlay, user interface and display effects are outside this detector.

### Sampling controls

Sampling controls affect variance. `lights` reserves 3% of the original distribution for support and
normalizes the rest. All-zero weights restore the original mix. `proposal` changes the density evaluated
in both directions. `roulette` scales surviving throughput by the reciprocal survival probability.
A pack that defines `roulette` keeps the full live walk's first roulette
event at depth three, including when users select early [path sampling](live-spectrum.md).
Photo and cinema use their offline sampling settings.
The pack language runs inside the native loop. To implement your own loop on a captured scene,
use the [Java ray API](ray-queries.md#trace-a-batch-without-a-queue) or register an integrator.
The renderer does not load CUDA programs from graphics packs.

`wavelength` lets a pack concentrate samples where its light or sensor is strongest. In this example
all sources have the same [narrow emission band](../examples/packs/line-light.sgi).

```ini
spectralgi 1
let line = exp(-pow((lambda-538)/1.8,2))
illuminant = 80*line
wavelength = line
```

The host estimates priority in one-nanometre intervals and builds an integer alias table for
complete four-wavelength packets. Every packet keeps its four equally likely hero rotations.
Each lane's integration weight is corrected by the exact ratio of original to new packet mass.
The table retains broad support, including a minimum of 32 tickets per occupied rule. Constant or
all-zero importance selects the original sampler. The integrator still evaluates the requested
light and material at the continuous sample wavelength. Removing `wavelength` leaves the light intact.
A poor hint can increase variance, particularly in scenes mixing line and white sources.

### Spatial post-processing

A sensor can produce negative scene-linear RGB channels. Spectral Ray Reconstruction,
photo development and cinema preserve them up to the active post stage. A visible test
for an X-only detector maps its negative green and positive red to approximately
equal display channels. Use `--look off` to isolate this response from night adaptation.

```ini
spectralgi 1
sensor = vec3(.25, 0, 0)
post = vec3(-value.y, -tap(uv).y, .38*value.x)
```

`value` and `tap(uv)` are display-linear colours before the final shoulder and transfer encoding.
`Environment.perceptualDisplay(true)` retains signed `post` results in [-10000,10000] for
the [display transform](colour.md#display-transform), including identity and stencil operations.
Older captures keep the [0,10000] output bound. The standalone `NativeBridge.programPost`
runs only the pack and retains its original nonnegative output contract.
`uv` is the centre of the output pixel with (0,0) at the bottom left. `texel` is
`vec3(1/width,1/height,0)`. The first two coordinates of `tap` address the unchanged input
image using bilinear filtering and clamped edges. There is no feedback from previously processed
pixels. A simple red-channel offset is

```ini
spectralgi 1
post = vec3(tap(uv + texel*vec3(2,0,0)).r,value.g,value.b)
```

See [lens](../examples/packs/lens.sgi) for radial distortion and [detail](../examples/packs/detail.sgi)
for a four-neighbour filter. The operation runs on the requested output resolution, including after
DLSS. It leaves coverage and depth unchanged, so use modest offsets around foreground silhouettes.
It cannot move the game's HUD or change the linear transport buffers. The low-resolution sky plate
used for terrain fog samples its own sky. The photo command accepts the same `--pack` option as
`preview`, applying edits in memory and leaving the input capture unchanged.

[Lamp roll-off](../examples/packs/lamp-rolloff.sgi) applies a logarithmic
shoulder to the largest channel above 0.8 and scales all three colour
components together. This keeps the relative channel values of a bright
lantern while bringing more of the variation into display range. The
join has unit slope. Test it with the `develop` or `photo` command and the
same exposure as the untreated image. With full output, the original linear EXR
remains available for a later grade.

## Sun showers

`Environment.roughDiffuse(true)` enables the [layered rough pigment model](materials.md#rough-pigments-under-a-dielectric-surface).
It uses the finished `albedo`, `roughness`, `f0` and `normal`, including overrides made by a pack.
The result is available through `RayBatch.evaluate` and `RayBatch.step`.
`Environment.roughGlass(true)` reads LabPBR smoothness at glass and ice boundaries. The
`frost` stage can override it even for legacy snapshots. In this stage `source` is one-hot in clear
glass, dyed glass, ice order. `albedo` is the linear dye colour or white. `normal` is the geometric
face normal. Sampled rough boundaries use a separate walk from the opaque portion of a tinted pane.
[Etched glass](../examples/packs/etched.sgi) repeats a pair of frosted bands in each block and leaves
ice alone. See [material transport](materials.md) and [sample-only events](ray-queries.md).

`Environment.rain(level)` controls regional cloud weather. `weather(local, thunder, flash, wetness)`
sets the local precipitation (negative for snow), independent lightning and surface moisture.
`rainbows(true)` enables sunlight scattered by liquid rain. The built-in atmospheric sky, a low
sun and a clear path from the rain to the sun are needed. `precipitation(false, 1)` keeps the
column at nominal density while hiding the resolved streaks. `precipitation(false, 0)` removes
both. `shutter(seconds)` controls streak exposure. A sky expression receives the combined RGB
dome and takes responsibility for its final colour. Leave that stage unset to preserve the
native wavelength-resolved rainbow. See [optical model and limitations](../tools/spectrum/README.md).

Use `Environment.precipitationField()` to read the optional, immutable map of nearby
precipitation types. With a map present, `rain()` controls intensity. Local weather still
drives the atmospheric sky and rainbow. The renderer samples the map at the positions of
falling drops and flakes, water impacts, beads on glass and exposed wet surfaces. An
experimental sky or integrator can call `field.weight(kind, x, y, z)` to use the same blend.
To restore uniform weather call `environment.precipitationField(null)` before setting
`weather(...)`. An explicit precipitation key in a weather track also removes the map.

For a stationary snow line at scene height 90, with a four-block transition between
sample centres at 88 and 92, a provider can use the following code. Set the eye's local
weather separately for the atmosphere. Reuse the field while its origin stays fixed.

```java
int side = PrecipitationField.SIDE;
byte[] types = new byte[PrecipitationField.SIZE];
for (int y = 0; y < side; y++) {
    int first = y * side * side;
    java.util.Arrays.fill(types, first, first + side * side,
            60 + 4 * y >= 90 ? PrecipitationField.SNOW : PrecipitationField.RAIN);
}
environment.rain(0.8f).precipitationField(
        new PrecipitationField(-30, 60, -30, 4, types));
```

Coordinates use the scene's floating origin. X varies fastest, followed by Z and Y.
The first XYZ triple locates the first sample centre. Outside the volume the nearest
face extends to infinity. The scene snapshot stores the map with the camera and
rebases it when the world origin moves. A missing map preserves the uniform model
used by older recordings.

Wind uses blocks per second, with heading in radians from +X toward +Z.
The game integrates both horizontal components after the last provider has
set `Environment.wind(heading, speed)`. This keeps the cloud mass, falling
particles and fine foam pattern in place when the heading changes. Particle
velocities, vertical cloud shear and the directional wave spectrum still
respond to the new wind. Pausing the clock preserves the drift. Rewinding
world ticks starts a new track. A fixed QA clock bypasses this integration.

To prescribe motion, call `cloudDisplacement(x, z)` in blocks. The pair
travels with the capture and can be read with `cloudDisplacementX()` and
`cloudDisplacementZ()`. For constant wind, `cloudTravel(d)` replaces that
pair with a distance along the current heading. With neither override,
standalone frames use speed times the frame clock.

For a headless sequence, keep a `dev.spectralgi.api.WindTrack` per shot.
For each frame call `track.apply(seconds, camera)` on a fresh, untracked
camera after program edits. Time is in double-precision simulation seconds.
An explicit displacement on any input sets the position for that frame,
so feeding a prior output back as the next input will hold it still.
The track interpolates velocity linearly between samples. Call `reset()`
on a cut or when starting another world. `WindTrackTest`, `CloudShadowTest`
and `PrecipitationTest` exercise the API and the rendered layers.

Build the [Sun Shower example](../examples/sun-shower/SunShower.java) with
`python tools/build-example.py sun-shower` and copy `build/examples/sun-shower.jar` beside SpectralGI.
It keeps a local rain shaft under broken clouds in the Overworld, except during thunderstorms.
This overrides visible weather in dry and snowy biomes too. It leaves gameplay and the server clock
unchanged. Remove the example jar and restart to restore biome-driven weather.

## Window films

The `glass_water` stage runs after `frost` on polished clear or dyed
vertical glass, including panes. It skips ice, tinted glass, solid
contacts and surfaces with a nonzero frosted width. It sees the
outward geometric `normal` even on a ray from inside the glass.
The source flags match `frost`. There is no view direction or
wavelength input. Opposite walks must see the same geometry.

The return value is `vec3(horizontal, vertical, present)`. Add the
horizontal component along world +Z on an X face or +X on a Z face,
and the vertical component along +Y, to the outward normal. The renderer
limits the two-dimensional slope length to 0.625 and normalizes the
result. A third component of 0.5 or more enables the water layer.
A dry texel starts at zero. A wet texel starts at the [rain bead](materials.md#rain-on-windows)
solution. The geometry is world locked across panes. A stage can also
add its own water layer in a dry or covered location.

```text
spectralgi 1
# Clear a horizontal strip 28 cm high in each pair of blocks.
glass_water = value * step(.07, abs(fract(position.y * .5) - .75))
```

Use `glass_water = 0` to keep the regular glass response in a storm,
or `glass_water = vec3(0, 0, 1)` to place a uniform water sheet over
the glass. Both boundaries still use their own indices from `index`.
[Window runoff](../examples/packs/window-runoff.sgi) animates the
slopes under the original coverage mask. The stage works in the RGB
and spectral walks. It also survives a trip through a scene archive.

## Weather stages

Try [drizzle.sgi](../examples/packs/drizzle.sgi) on a rainy path or at
a snow line. The surface film and visible precipitation are independent.
For a quick test, `streak = source.y` hides liquid drops while leaving
the snow, sky, lighting and wet ground intact.

`rain_film` runs on eligible surfaces **after** dry material edits and
before applying the water response. Shelter, dry weather, metals
and submerged faces keep their usual rules. Exposed foliage accepts
only the Y output. Its input X and Z are zero and its source is
`(1, 0, local wetness)`. The leaf's underlying reflectance and
transmittance pair stays intact. The stage can suppress
wetting on a material with `rain_film = value * step(.5, tag)` if the
pack uses tag zero to mark it.

| Input | X | Y | Z |
| --- | --- | --- | --- |
| `value` | Darkening and clumping | Water coating | Pool normal smoothing and ripples |
| `source` | [Terrain storage](daylight.md#drainage-on-wet-blocks), 1 on a plain | Porosity | Local wetness after the liquid fraction |

All three outputs are clamped to [0,1]. Pool normals affect near-horizontal
surfaces. Use `glass_water` for window beads.

The [SnowCoating](../src/main/java/dev/spectralgi/api/SnowCoating.java)
record stores water equivalent in mm (0–8) and optical radius in µm
(40–2000). For instance, `environment.snowCoating(new SnowCoating(.8f, 90))`
applies fresh powder. A null record or zero mass removes it. The getter
returns null on bare scenes. In a recorded climate field the snow fraction
masks the mass, even when precipitation has stopped. Use
`environment.precipitationField(null)` for an intentionally uniform override.
Camera extensions 9–16 add two floats after the optional height layer and
before local fog volumes. Earlier versions keep their original layout.

Use `--snow-coating .8,90` or `--snow-coating off` on a captured scene,
or `set snowCoating .8,90` in a film script. The latter overrides the
game's storm clock for this shot. During replay the shutter interpolates
ice mass and ice area, preserving the contribution from smaller grains.

The `snow` stage runs after surface edits and the rain film. It requires
a positive supply, a cold fraction above zero and an eligible exposed
hit. Eligible hits include the top spray of a tree and the narrow
fringe where wind can carry snow across the edge of a high overhang.
A metal, a steep slope, a non-leaf transmitting layer or a fully
sheltered point skips this stage. To keep foliage clear, multiply
`value.x` by `1-leaf` and preserve the other coordinates.
Use [footpath.sgi](../examples/packs/footpath.sgi)
to sweep a strip at a chosen world X.

| Input | X | Y | Z |
| --- | --- | --- | --- |
| `value` | Local mm after shelter, drift and slope | Roughness, initially 0.78 | Normal relief, initially 1 |
| `source` | Regional mm | Radius in µm | Local snow fraction |

The result is limited to 0–8 mm, roughness 0.15–1 and relief 0–4.
`snow = 0` leaves the underlying material alone. In a ray query,
`RayBatch.Result.snowScattering()` returns the dimensionless scattering
thickness of the [spectral layer](materials.md#powder-on-a-substrate).
It is zero for the thin RGB approximation on wood fibres or pile.

`precipitation` and `streak` run on a particle visible to the camera.
Both see the physical position, the viewing direction and
`source = vec3(is_rain, is_snow, local_fraction)`. Horizontal position
uses the same 4096-block wrap as a material. Precipitation must be
enabled. These stages cannot place a drop behind an opaque surface.

- `precipitation` takes lit, linear RGB as `value`. A window still
  attenuates and tints the result. With `illuminant`, `sky_bands` or
  `sensor`, this is signed RGB after spectral detection. The camera's
  spectral observer also sees the small neutral floor in dark scenes.
  A lamp supplies its original sampled position, normal and incoming
  direction. The visibility proposal stays independent of these edits.
  Other packs retain the nonnegative RGB input. The fixed-point buffer
  limits each radiance component to magnitude 48 before accumulation.
  Live particles use 32 wavelength samples per source, stills use 472.
  With a custom `wavelength` distribution, half the readout density
  remains uniform and stills use 944 samples. The ordered CDF uses the
  same 1 nm importance estimates as the path proposal. These are
  samples of the continuous source and observer functions.
- `streak` starts at `vec3(1,1,1)`. The components multiply optical
  depth in [0,2], projected radius in [0.25,2], and shutter time in
  [0,1]. Optical depth is applied before resolving opacity, so halving
  it gives less than a twofold decrease in dense overlapping streaks.
  Set the last multiplier to zero for an instantaneous exposure. The
  position, motion between frames and lighting are unchanged.

`GraphicsProgram.stageBits()` returns all stage presence bits as a Java
`long`. Use `stages()` for a set of names and `readsPostImage()` to
detect neighbour reads. The original `stageMask()` returns only the
lowest 32 bits. Archives store the original stage numbers and append
new stages without moving existing ones.

## Author a recording

[RecordingWriter](../src/main/java/dev/spectralgi/RecordingWriter.java) is
a Java 21 streaming interface for render tools and mods. It requires no
Minecraft classes and no native renderer. Start with a loaded snapshot.
Write nondecreasing timestamps, frame state and only the sections that
changed. The camera can carry a different graphics program at each instant.

```java
var base = SceneSnapshot.load(Path.of("lake.sgscene"));
try (var shot = RecordingWriter.create(Path.of("turn"), base)) {
    for (int i = 0; i <= 90; i++) {
        float t = i / 30f;
        float[] view = Environment.from(base.camera)
                .wind(.55f, 2 + t).cloudTravel(2*t + .5f*t*t).snapshot();
        view[18] = base.camera[18] + t;
        shot.frame(t, view, base.originX, base.originZ, base.exposure);
    }
    shot.finish();
}
```

`frame` accepts an optional list of `SceneSnapshot.Section` records.
The last update for a key persists until a replacement or a zero-count
deletion. Each quad contains four vertices of local float XYZ, float UV,
packed colour, then one 32-bit material for the whole quad. Use native byte
order and 100 bytes per quad. The writer reads from offset zero and retains
no reference to caller buffers. Entity rows can be added with `texture` if
the base atlas reserved space below `atlasUvRows`.

Call `finish()` to close the streams and move the staging directory into
place. The output path must be new. A competing writer cannot replace the
first finished shot. Closing without finishing discards the private take.
Use one writer per thread. The [WakeDirector example](../examples/cinema/README.md)
drives an actual recorded mesh, a moving pressure source and the camera.
See [Camera paths](camera.md#camera-paths-and-live-playback) for live and
offline playback conventions.

## Driving a boat wake

Pass a `dev.spectralgi.api.HullTrack` to `Environment.hull`. For example, a
boat at a waterline of 62.89 is travelling about four blocks per second,
then starting a turn. Positions are in blocks, relative to the same XZ origin
as the view. Y is absolute. Use two to eight pairs, oldest first.

```java
var trail = new HullTrack(62.89f, 0, .25f, 1,
    -5, 2,  -4, 2,  -3, 2,  -2, 2,
    -1, 2,   0, 2.1f,  .9f, 2.5f,  1.6f, 3.2f);
float[] frame = Environment.from(camera)
    .waves(true, .35f).waterGeometry(1)
    .hull(trail).snapshot();
```

The first four arguments are surface elevation, age of the last point in
seconds, sample spacing in seconds (0.005–0.300) and pressure gain (0–3,
excluding zero). Advancing the age lets already generated waves spread
after a cut. Keep the animation clock nonnegative and include water faces
beneath the path. `clearHull()` and `clearImpacts()` are independent.
`interactionWaves(false)` disables the moving pressure solver and switches
point impacts to analytic rings. A camera rebase can translate the lightning
stroke, point impacts and hull together via `translateEvents(oldX-newX, oldZ-newZ)`.
See [Moving hulls](water.md#moving-hulls) for domain and speed limits.

## Dry volumes

The `WaterExclusion` API lets an authored entity displace water inside a
closed hull, below a hatch or in an air pocket. Add one record per box to
the entity section. It is part of the count, uses the same coordinate space
and transforms with the other geometry. The first point is the centre.
The other three are the centres of adjacent faces. Store the physical walls
and bottom as normal opaque quads.

```java
import dev.spectralgi.api.RayBatch.Vec3;
import dev.spectralgi.api.WaterExclusion;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

var hold = new WaterExclusion(new Vec3(8, 4, 8),
    new Vec3(.72f, 0, .54f), new Vec3(0, .39f, 0), new Vec3(-.30f, 0, .40f));
ByteBuffer mesh = ByteBuffer.allocateDirect(100 * (count + 1)).order(ByteOrder.nativeOrder());
mesh.put(quads.duplicate().position(0).limit(100 * count));
hold.put(mesh);
var section = new SceneSnapshot.Section(sx, sy + SceneSnapshot.ENTITY_KEY_Y, sz, count + 1, mesh.flip());
```

The three perpendicular vectors are half-edges. This record removes water
interfaces in the box and has no intersection of its own. A box extending
through an open side of a ship can leave a hole. In a live scene use
`TRACED_KEY_Y` for a visible mesh or `ENTITY_KEY_Y` for a secondary-only
mesh. See [Dry interiors](water.md#dry-interiors) for the automatic game
capture and [Airborne droplets](water.md#airborne-droplets) for spray.

## Ship a Fabric extension

Use [PolarLight.java](../examples/polar-light/PolarLight.java) and its
[fabric.mod.json](../examples/polar-light/fabric.mod.json) as a starting point. Declare a client-side
`spectralgi` entrypoint implementing [SpectralExtension](../src/main/java/dev/spectralgi/api/SpectralExtension.java).
Compile against the mod jar with Java 21. The public API has no Minecraft or Fabric API dependencies.
A minimal build from a repository checkout in PowerShell is

```powershell
$classes = New-Item -ItemType Directory -Force build/polar-light
javac --release 21 -cp build/libs/spectralgi-0.6.0.jar -d $classes.FullName examples/polar-light/PolarLight.java
jar --create --file build/polar-light.jar -C $classes.FullName . -C examples/polar-light fabric.mod.json
```

Install both jars in a test instance. Extensions are applied in mod ID order. Each later assignment replaces
that stage. The local pack has final priority. `-Dspectralgi.extensions=false` disables Fabric providers.
An extension throwing a runtime or linkage exception is quarantined for the session. Check the client log.

* Compile immutable programs once. `graphics(Frame)` can choose a precompiled program for each dimension.
  Return `GraphicsProgram.EMPTY` to leave prior stages untouched. Never wait for disk or network in a callback.
* `environment(Frame, Environment)` edits a private camera description. Use `sun`, `sky`, `clouds`, `night`,
  `aerialPerspective`, `haze`, `exposure`, `wind`, `waves`, `waveSpectrum`, `waterGeometry`, `wetSurfaces`,
  `precipitation`, `rainbows`, `shutter`, `roughGlass`, `roughDiffuse` and `subsurface` to control the frame.
  `waves(true, 1).waveSpectrum(true).waterGeometry(2).whitecaps(1)` selects the [Fourier waves](water.md),
  the fine displaced mesh and wind-driven foam. These settings leave the saved world intact.
  `clouds(true, .43f, 192, 62, 1).cloudRadius(10)` selects wavelength-dependent
  [single scattering](daylight.md#sunlight-in-clouds). The effective radius accepts
  6–14 µm or zero for legacy lighting. Reading a capture without the setting returns zero.
  `cloudIce(.5f)` changes this same layer to [ice crystals](daylight.md#ice-clouds),
  half smooth and half rough by extinction. `cloudIce(0)` is rough ice. `cloudIce()`
  returns −1 when the liquid or analytic profile is active. Set `cloudRadius(10)` to
  return to liquid. For a captured scene choose `--cloud-ice 0.5` or `--cloud-radius 10`.
  Neither switch enables clouds on a cloudless capture. The layer still respects the
  pack's density and cloud chart. A replacement `sky` expression receives the projected
  light at map resolution. Keep the stock sky for full angular and spectral detail.
  For an existing scene with clouds or waves, `--cloud-radius 10 --whitecaps 1` overrides
  both values for a preview, photo, cinema frame or baked copy. The overrides leave the source untouched.
  Use `Environment.parameterCount(camera)` to locate an embedded graphics program. A camera
  may carry a tagged weather record of variable length, including local volumes, a
  precipitation grid and hull history. Short legacy cameras report their original
  length. The optional fields leave the full 2,016 four-float
  words available to the pack. Use `Environment.from(camera).snapshot()` to preserve the embedded program.
  A replacement `sky`, `key` or
  `illuminant` program takes over the lighting model and disables the stock clear-air camera segment.
  `Frame.x/y/z` are world coordinates. For `impact` subtract `originX` and `originZ` from horizontal
  world coordinates. Supply an age in seconds. Up to eight active impacts fit in a capture.
* `pigment(sprite, current)` can return e.g. `Pigment.MALACHITE` for a custom mineral
  texture or `Pigment.GENERIC` to disable selection. Ordinary and cutout materials and
  built-in diffusion profiles have room for the ID. Authored diffusion maps use the high
  bits for a chart key, so select those with the `pigment` program stage instead.
* `leafOptics(sprite, current)` edits the [transmitted spectrum](materials.md#backlit-leaves)
  of a fancy cutout. Returning a profile also identifies an ordinary non-emissive sprite
  under a custom name as foliage. This is independent of the diffuse pigment.
  Return `LeafOptics.NONE` to remove the measured ratio. A specular map starts with
  `NONE` so the authored lobe remains intact. An extension can opt back in explicitly.
  See [PolarLight](../examples/polar-light/PolarLight.java) for a custom tree.
* `materialGraph(sprite)` can supply an [immutable material](#author-a-material-once) in API version 3.
  Its default is empty. Existing version 2 providers can keep using their original callbacks.
* `material(sprite)` selects `SKIP`, `EDIT` or `EMITTER` when building the atlas. `texture(MaterialTexture)`
  receives copies with R in the least-significant byte. Respect the authored-map flags when implementing a
  fallback. Only edits to `specular()` and `normal()` are published. Return `EMITTER` to mark ordinary
  surfaces as lamps and set specular alpha 1–254 on emitting texels. Zero and 255 remain dark.
* `MaterialTexture.spec(roughness,f0,porosityOrSss,emission)` packs the LabPBR channels. Use codes 230–237
  for iron, gold, aluminium, chromium, copper, lead, platinum and silver respectively. See
  [the data and generation procedure](../tools/materials/README.md). Preserve the source texture's UVs and
  authored palette to retain the block's appearance.

### Author a material once

[Kiln](../examples/kiln/README.md) builds two small mods and a standalone
studio. A graph computes texture channels when a sprite or detail page loads.
A hit on a mesh reads the resulting maps. Repeated blocks share that work.
For view-dependent changes use the material stage of a graphics program.

```java
private static MaterialGraph.Instance brushed() {
    var g = new MaterialGraph.Builder();
    var u = g.input(MaterialGraph.Input.U);
    var polish = g.parameter("roughness", .17f, .08f, .65f);
    var ridge = u.add(-.5f).abs().smoothstep(.35f, .44f);
    return g.output(MaterialGraph.Output.ROUGHNESS, polish.add(ridge.multiply(.18f)))
            .relief(ridge, g.constant(.014f)).compile().instance();
}

private static final MaterialGraph.Instance JADE = brushed();
private static final MaterialGraph.Instance MILK = JADE.with("roughness", .31f);

@Override public java.util.Optional<MaterialGraph.Instance> materialGraph(String id) {
    return switch (id) {
        case "minecraft:block/cyan_terracotta" -> java.util.Optional.of(JADE);
        case "minecraft:block/white_terracotta" -> java.util.Optional.of(MILK);
        default -> java.util.Optional.empty();
    };
}
```

Build each expression with one `MaterialGraph.Builder`. The builder shares
common expressions, allows up to 512 nodes and removes unused work at
compile time. Instances share the program. `with` returns a new parameter
set. The compiler separates constants, rows, columns and texel work. The
interpreter operates in spans of 128 texels. A long chain of operations
over U only has to cache the values read as outputs or used in a
per-texel expression. The cache holds up to 256 KiB per job. A larger
set of results is recomputed by span. A V-only chain runs once per row.
Use the [bake benchmark](testing.md#material-graph-baking) to check the
cost of both cases.

* `U` and `V` are local texel centres. Colour inputs use normalized sRGB
  bytes. `LUMINANCE` uses linear light. Outputs use the unit interval,
  except for signed normal components.
* `relief(height, depth)` publishes height and differentiates the float
  field before quantization. Depth is a fraction of the sprite span.
  The three-row filter excludes transparent neighbours and the next
  sprite. Alternatively supply both `NORMAL_X` and `NORMAL_Y`.
* `POROSITY` and `SUBSURFACE` occupy the same byte. Choose one. Use
  `conductor` for a measured metal or `REFLECTANCE` for a dielectric.
  An active `EMISSION` output registers eligible ordinary surfaces as
  lights. See [Lantern Pool](../examples/lantern-pool/LanternPool.java).
* An authored `_s` protects the specular plane and an authored `_n`
  protects the normal plane. `overrideAuthored(true)` opts an instance
  into changing its specified channels on either plane. UVs, albedo and
  alpha coverage stay intact.
* Providers run in mod order. A provider's graph precedes its mutable
  callback. Only the renderer's closed expressions can run on a detail
  decoder thread. For an offline scene call `instance.bake(texture)`
  or supply strided RGBA word buffers to `bake`.

For authored meshes, store four outward, scene-space normals with
`VertexNormals.pack(x,y,z)` in the corner tint fields and mark a plain
solid or alpha cutout with `VertexNormals.material(word)`. A pigment
byte is allowed. Keep distinct normals on opposite sides of a crease.
The texture supplies the colour and can carry a normal map. Geometry,
ray offsets and visibility still use the triangles. The
[studio](../examples/kiln/Studio.java) generates the same lathed mesh
with and without these normals for an exact topology comparison.

### Change a finish on a block model

For supported models rendered outside the terrain mesh, override the
version 2 `SpectralExtension.modelSurface` callback. The renderer asks
for the body and, where applicable, a `LATCH` or `LEG`. It caches answers
per block until resources reload. Each provider receives the previous
provider's choice. Return it for unrelated parts.

```java
import dev.spectralgi.api.ModelSurface;

// In a SpectralExtension implementation
@Override public ModelSurface modelSurface(
        String block, ModelSurface.Part part, ModelSurface current) {
    if (block.equals("minecraft:trapped_chest") && part == ModelSurface.Part.LATCH)
        return new ModelSurface.Conductor(ModelSurface.Metal.COPPER, .42f);
    return current;
}
```

`Matte`, `Wood` and `Fabric` take a pigment. Wood takes a model UV
grain axis and a fraction. Fabric takes pile coverage. `Conductor`
takes one of eight metals and a roughness. All of these keep the
original colour texture and cutouts. The chosen word travels in the
quad, so the extension is unnecessary when replaying a capture.
Selection is per block ID, independent of the camera and world position.

The callback changes the material of geometry already supported by
the recorder. Custom renderers, text and multi-pass banners still use
the game draw. See [model coverage and default materials](materials.md#block-models).

### Set the subsurface profile of a sprite

Use the optional `diffusion` callback in the version 2 API to override the
lateral scattering profile. The atlas calls it once per sprite. Empty means
the built-in profile or the resource pack. Return the previous value for
other sprites so providers can compose.

```java
@Override public Optional<DiffusionProfile> diffusion(
        String sprite, Optional<DiffusionProfile> current) {
    if (!sprite.equals("minecraft:block/honeycomb_block")) return current;
    return Optional.of(new DiffusionProfile(.125, .052, .014, .90, false));
}
```

Import `java.util.Optional` and `dev.spectralgi.api.DiffusionProfile`.
The first three values are lengths in blocks at 610, 550 and 460 nm. In
the example the red component spreads farther into shadow than blue.
The fourth value is the spatial weight. Zero keeps scattering at the
hit. Set the last argument to true to multiply this weight by the local
LabPBR mask. Blue codes 0–65 have zero weight and 255 has full weight.
Use `material` and `texture` to paint the mask. A provider that only
chooses a uniform profile can leave both at their defaults.

[**Mineral Light**](../examples/mineral-light/MineralLight.java) shares
one profile across quartz faces and makes calcite veins visible at a
shadow boundary. It preserves authored specular maps. Build it with
`python tools/build-example.py mineral-light`. Install the jar next to
Spectral GI and reload the atlas after resource changes.

- The override applies to eligible opaque quads. Emission, cutouts,
  metals, leaves and transparent media retain their own transport.
  A custom profile replaces a built-in profile, including its finite
  ice or snow layer. Use a custom profile for lateral scattering only.
- The profile takes the high byte normally used by `pigment`. Use the
  per-hit `pigment` graphics stage for spectral tinting on this material.
- A headless baker can write `profile.material()` directly into a solid
  quad. Inspect `DiffusionProfile.attached(material)` to read back
  the quantized values. The word, mask texture and geometry travel
  with a snapshot. No installed provider is needed at render time.
  [Chart construction and precision](materials.md#custom-diffusion-profiles)
  describe the compact representation.

### Query loaded blocks

Version 2 of `SpectralExtension` adds a third argument to the optional
environment callback. Existing two-argument implementations still run.
Override one form. The three-argument form receives a
[FrameBlocks](../src/main/java/dev/spectralgi/api/FrameBlocks.java)
view of the currently loaded client world. This example places a small
mist volume above a lit campfire without forcing a chunk load.

```java
@Override public void environment(Frame frame, Environment env, FrameBlocks blocks) {
    var puffs = new java.util.ArrayList<>(env.fogVolumes());
    for (var fire : blocks.nearest("minecraft:campfire", 12, 8)) {
        if (puffs.size() == FogVolume.LIMIT) break;
        if (!"true".equals(fire.properties().get("lit"))) continue;
        var above = blocks.at(fire.x(), fire.y()+1, fire.z());
        if (above.isEmpty() || !above.get().id().equals("minecraft:air")) continue;
        puffs.add(new FogVolume((float)(fire.x()+.5-frame.originX()), fire.y()+1.3f,
                                (float)(fire.z()+.5-frame.originZ()), .4f, .9f, .4f, .22f));
    }
    env.fogVolumes(puffs);
}
```

- `at` takes absolute block coordinates. Loaded air has an ID like
  other blocks. A missing chunk or an out-of-height coordinate gives
  `Optional.empty()`.
- `nearest` takes a registry ID, a radius from 0 to 64 and a result cap
  from 1 to 256. It searches around the block containing the camera.
  Equal distances preserve traversal order. A valid unregistered ID
  gives an empty list. Results can omit loaded blocks beyond the cap.
- A sample carries its integer coordinates, ID, serialized state
  properties and emitted Minecraft light level (0–15). This last value
  excludes resource pack changes and illumination by other sources.
  Samples and lists are immutable. You may keep them. The view itself
  expires on return and rejects other threads.
- Query in moderation on the render thread. Cache small lists and
  refresh them after movement, clock jumps or a dimension change.
  Reference accumulation holds the edited frame. The headless renderer
  replays the resulting fields without accessing a world or the extension.

[Bubble Columns](../examples/bubble-columns/BubbleColumns.java) groups
vertically adjacent `minecraft:bubble_column` blocks by their `drag`
property. Two parcels per block follow each run. The sample refreshes
at least every five game ticks, handles a moving origin and preserves
the earlier provider's volumes. It only adds a run when it fits.
Build with `python tools/build-example.py bubble-columns` and place
the resulting jar next to the mod. In a disposable test pond, compare
a column over soul sand with one over a magma block. Use clear source
water all the way up. Remove both bases and check that the added clouds
disappear. The game keeps control of entity motion.

## Test a pack

For a lamp or material expression, first try the [CPU material lab](testing.md#measure-a-material-without-the-game).
Its direct lighting test can isolate the spectrum incident on a sample, the projected scattering term and
the outgoing spectrum. A pair of programs can share a source file with a line containing `---` between them.
The lab uses `source.z` for its three lights. Sun and sky expressions need an environment test.

`PackFileTest` checks the example directory and reload behaviour. `GraphicsProgramTest` checks the compiler,
Java/native archive validation and display operations. `SpectralPackTest` checks a narrow-band source, a
thermal source, a water layer with known thickness, phase directionality, dielectric throughput, a sky
and reflected light. Use `-Dall=true` before the Java source path for all integrator variants. Run rendering
tests from a scratch folder. Keep the same camera, scene and seed when comparing a stage against an
identity program. Compare linear region sums and raw EXRs before applying a display transform.

## Developing cinema frames outside the game

`Headless cinema recording new-name --pack changes.sgi` reads the override once.
At each sampled time, the override replaces only the named stages of that recorded
camera. Use `--pack none` to clear recorded programs. Omitting `--pack` replays them.

For [motion blur](camera.md#exposure-over-time), try `--shutter-angle 180
--time-samples 9 --interpolate on`. Each time has its own transport estimate
and uses the full sampling budget. A [Java integrator](ray-queries.md) sees
the evaluated geometry, lens, medium and lighting on entry. Use
`Frame.seconds()` for the time and `Frame.seed()` for each stream.
Post effects run once on the exposure. `RenderQueue.renderCinema` polls
its cancellation callback while rendering, including between path tracing
tiles. Keep the callback fast and free of I/O.

Add `-Dspectralgi.cinemaAov=true` before the main class to save reconstruction
planes. Add `-Dspectralgi.cinemaRr=1` for DLAA jitter and the extra material
guides. The default cinema path needs neither dump. A 1920 by 1080 RR frame
alone uses about 134.5 MiB. Plan space for all frames before enabling dumps.

[FilmFrame](../src/main/java/dev/spectralgi/FilmFrame.java) reads an AOV file
without launching Minecraft or loading native code. Planes are bottom-up and
mutable. The API uses the recorded exposure and program only when requested.
Call `NativeBridge.loadOffline()` before filtering or running a post stage.

```java
Path source = Path.of("frame-00000.aov");
FilmFrame f = FilmFrame.read(source);
NativeBridge.loadOffline();
try {
    float[] linear = f.denoise();
    float[] display = f.develop(source, linear, f.w(), f.h(), f.exposure(), true);
    FilmFrame.writePng(Path.of("graded.png"), f.w(), f.h(), display);
} finally {
    NativeBridge.offlineClose();
}
```

When requested, photo EXR export saves `water-path.exr` beside the film.
Cinema EXR or AOV export saves `frame-NNNNN-water-path.exr` at capture
resolution. Keep the single-channel Y file beside the matching AOV.
The path-aware overload above reads the file if available and checks
the dimensions before upscaling it. The overload without a source path
supplies no guide. For a still, read the matching plane with
`FilmImage.waterPath(path)` and pass it as the last argument to
`FilmImage.develop(exposure, camera, look, guide)`.

Use `dev.spectralgi.FilmFrame` and `dev.spectralgi.NativeBridge` from the mod jar.
For temporal 2x processing, feed the same offline instance one sequence at a time.
Call `f.upscale(linear, first)` before `develop` and double both display dimensions.
Set `first` on cuts, gaps and changes of detector. The working buffer conversions
in [FilmSpace](../src/main/java/dev/spectralgi/FilmSpace.java) are for filter
implementers. A caller using `denoise` or `upscale` already gets linear RGB back.
The optional precipitation layer is stored separately, outside denoiser history.
The two promo tools apply the pack to PNG outputs and leave the RR EXR master
ungraded. Set `-Dlook=true` to also apply the shared light look to those PNGs.

### AOV layout

All fields are little-endian, four bytes per float or integer. The legacy header
contains width, height and exposure. With `n = width * height`, the next fields
are beauty, albedo and camera-space normals (3n each), then motion (4n,
previous x/y, view depth, validity). A jittered frame includes `RR01`, two
jitter floats, 32 camera floats and a 4n specular RGB and roughness plane.
A final `CAM1` tag, integer count and complete camera block preserve the
environment and bounded graphics program. This trailer is optional. Old RR01
readers can stop after the specular plane. Validate sizes before allocation.
New writers publish only a complete file. Raw film and postprocessed display
values have different units. See [signed reconstruction](reconstruction.md).
