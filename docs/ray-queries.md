# Writing a spectral integrator

[Prism Path](../examples/prism-path/PrismPath.java) is a Java 21 integrator for photos and movies. It controls the camera samples, wavelength estimator, direct lighting weights, dielectric splitting, path termination and film contributions. Each bounce sends a compacted batch of rays to the same OptiX scene and transport functions used by the built-in walks. It runs as a Fabric extension or in a JVM with only the two jars on its class path.

For a live weather controller, a material or a post effect, start with [graphics packs and frame callbacks](extensions.md). The photo API adds a full sampling loop. Java round trips move 64 input bytes and 256 result bytes per event. The native real-time and cinema loops keep their own scheduling, motion guides and device-resident state.

## Run the example

Run in the project root after building the renderer. Use a fresh output name and a local scene capture. On Linux the Java classpath separator is `:`. The bundled NVIDIA runtime targets Windows.

```powershell
python tools/build-example.py prism-path
$renderer = 'build/libs/spectralgi-0.6.0.jar'
$provider = 'build/examples/prism-path.jar'
$main = 'dev.spectralgi.Headless'
$cp = "$renderer;$provider"
$opts = @('--integrator','prism_path:pt','--size','640x360','--seed','52','--look','on')
java --enable-native-access=ALL-UNNAMED -cp $cp $main photo lake.sgscene take1 @opts --samples 64 --keep-film on
java --enable-native-access=ALL-UNNAMED -cp $cp $main photo lake.sgscene take2 @opts --samples 256 --resume-from spectralgi/renders/take1/checkpoint.bin
```

The second command continues the 64 samples to **256 total**. The worker writes `beauty.exr` in signed scene-linear RGB and auxiliary EXRs from the guides. The default photo denoiser writes a separate `denoised.exr`. If the camera has active precipitation, the worker writes a premultiplied `weather.exr` and a linear `composite.exr`. The display look and post stages affect `final.png`. Inspect `render.txt` for the provider, revision and completed samples. An external estimator's physical guarantees depend on its implementation.

In game, put both jars in the instance's `mods` directory, open the offline settings and cycle **Integrator extension**. The choice also appears in the settings of an individual photo or cinema job. Select Off to restore the built-in choices. A missing provider fails the job explicitly. A scene capture and a queue export carry no Java implementation.

## Register a provider

Implement [SpectralIntegrator](../src/main/java/dev/spectralgi/api/SpectralIntegrator.java). Use a stable lowercase `mod_id:name` and a revision identifying the sample sequence and estimator, including provider-specific settings. Increment the revision if a continuation from an earlier film would be invalid. A change to the scene, graphics program, seed, estimator, resolution or revision rejects an incompatible checkpoint. The host handles progress, stopping budgets, snapshots, denoising and outputs.

* For Fabric, add the `spectralgi:integrator` entrypoint to [fabric.mod.json](../examples/prism-path/fabric.mod.json). The namespace must match the provider mod ID. `-Dspectralgi.extensions=false` disables Fabric providers.
* For the CLI, list the class in [META-INF/services/dev.spectralgi.api.SpectralIntegrator](../examples/prism-path/META-INF/services/dev.spectralgi.api.SpectralIntegrator). The CLI queries ServiceLoader for a namespaced integrator only when one is requested. Use `--device gpu`. Install only trusted Java extensions.
* The host calls `open` once per photo run or sampled cinema instant. Use the supplied scene within the returned session. Release any provider-owned resources in `Session.close`. Keep render state out of the shared provider.
* For each pass, fill one tile at a time. Passes start at zero and may resume at a nonzero index. Tile dimensions can shrink at the edges. The maximum is 256 × 256. Generate each estimate from the seed, global pixel coordinates and pass. Noise estimates assume independent passes. A method that needs a persistent photon map or Markov chain must restore that state itself or use a standalone driver.
* Write every RGB triplet, including black paths. Values are **one sample**, with wavelength and path weights applied. Preserve signed values. The host validates the sample and accumulates the first two moments. A missing value or overflow fails the job before a partial pass can become a checkpoint.
* `Tile.guides` accepts linear RGB albedo, a world-space normal and forward view depth in blocks. Default guides are zero. The depth pass comes from pass zero. Keep the arrays inside the callback. The denoiser and display stages use the selected photo settings.
* The host chooses the camera aspect from the requested dimensions. `Frame.direction` takes two uniform random variates for the native box or truncated Gaussian filter. A provider may implement its own filter or camera.

## Reproducible samples

[SampleSequence](../src/main/java/dev/spectralgi/api/SampleSequence.java)
makes a scrambled Sobol point from the image pixel, frame seed and pass.
It allocates no tables per pixel. Give each independent decision its own
coordinate. The first five coordinates match the built-in photo path
tracer for the same seed, pixel and pass. The API leaves the remaining
six to the provider.

```java
int x = tile.pixelX(i), y = tile.pixelY(i);
var point = frame.samples(x, y, tile.pass());
var ray = frame.ray(scene, x, y, point);
sampler.sample(point, nm, weights);
for (int lane = 0; lane < 4; lane++) {
    int row = scene.primary(rays, ray, nm[lane], point.seed(lane), DIRECT | SOLAR);
    roulette[row] = point.seed(4 + lane);
}
```

Here `sampler` is `scene.wavelengths()`. The overload that accepts a
`SampleSequence` samples the centre of the selected 24-bit wavelength
ticket. Passing `point.value(SampleSequence.WAVELENGTH)` directly to the
double overload always chooses the same edge of each ticket. This can
shift the average response of a spectrum with a steep slope inside a
1 nm bin. For a continuous uniform double in [0, 1), pass it unchanged.
Prism Path revision 7 uses the new overload and needs SpectralGI 0.5.0
or later. Start a fresh film when upgrading from an earlier revision.

Keep the roulette seed alongside the
wavelength and path weight as rays move through the queue. Use
`SampleSequence.random(roulette[row], depth)` at a survival decision.
The ray query's continuation seed belongs to its own stream. Starting
another stream from a tile origin or the current queue row changes the
image when the host changes tile size or an earlier ray terminates.

Each power-of-two prefix up to 65,536 samples stratifies every axis.
At 65,536 a new scramble starts. Estimates from a single scramble are
correlated, so use different seeds for independent error measurements.
The host's per-pass noise readout is a heuristic for these sequences.
[IntegratorParity](../tests/IntegratorParity.java) checks Prism Path
by rendering a whole frame and then its tiles in reverse order on each
side of the scramble boundary. Set `-Dtiles=true` to exercise another
provider in the same way.

## Render a film

```powershell
java --enable-native-access=ALL-UNNAMED -cp $cp $main cinema recording rain @opts --samples 32 --fps 24 --weather-track examples/weather/shower.txt --denoiser temporal
```

Use a folder containing `base.sgscene`. See [weather tracks](camera.md#weather-tracks)
for timing, holds and wind. Cinema opens one session per sampled time. Scene
edits, section deletions, new skin textures, floating origins, camera paths, lens,
time, medium and weather are applied before `open`. The queue keeps the acceleration
structure resident and uploads changes between frames. The frame handle expires
after `Session.close`, including on cancellation or an exception. Directly opened
`RayScene` instances remain independent.

- `frame.frameIndex()` is zero based in the **whole** clip. `frame.frameCount()`,
  `frame.fps()` and `frame.seconds()` retain that timeline during range renders.
  `frame.cinema()` is false on a still. `scene.camera()` returns a copy of the
  view and embedded program. Use `Environment.from(scene.camera())` to inspect it.
- `frame.frameSeconds()` gives the centre of the output frame. Animate at
  `frame.seconds()`, the current [shutter sample](camera.md#exposure-over-time).
  `frame.shutter()` describes the temporal aperture. `frame.timeSample()` is
  zero based. For example, the three sample times at 2 fps, 180° and frame 1
  are approximately 0.4167, 0.5 and 0.5833 seconds.
- The host varies `frame.seed()` across the temporal samples. The same index
  uses the same stream in adjacent frames. Mix in the absolute frame index
  for decorrelated noise. Return one complete estimate at the current time.
  The host averages signed radiance, then denoises and applies display effects.
- Support arbitrary starting frames and skipping completed frames on resume.
  Cancellation can arrive between tiles. Close the session even if only
  part of a frame was sampled. No incomplete exposure is indexed.
- `Frame.direction` and `Frame.ray` include any reconstruction jitter. Custom
  camera samplers should add `filmShiftX()` and `filmShiftY()` in pixels once.
  The host reconstructs motion and depth from the recorded camera and geometry
  when temporal denoising or saved AOVs require them. Your RGB, albedo and normal
  samples remain yours. For a projection that departs from the recorded lens,
  use `--denoiser oidn` or `none`. The native flow will not match a fisheye or a
  custom ray warp. Star isolation is reserved for known native sampling filters.
- The shutter layer is applied after reconstruction. To process saved guides,
  call `frame.compositeWeather(path, clean, width, height)` before display.
  This reads a matching premultiplied companion, if present. It resamples both
  colour and alpha together when upscaling.

[CinemaIntegratorTest](../tests/CinemaIntegratorTest.java) implements a small
provider and replays changing geometry. It checks signed estimates, motion,
lifetime, fail-and-retry, an isolated frame, a repaired AOV and archive import.

## Sample the lens

A provider can support the [thin lens](camera.md) by overriding
`supportsLens()` to return true and using the position as well as the
direction of each camera ray. The default is false so an old provider
cannot silently ignore an aperture. `Frame.direction` remains a pinhole
helper. `Frame.ray` draws a pixel filter offset and an independent pupil
offset. Keep the ray for all lanes of the same packet.

```java
boolean lens = frame.lens().enabled();
var ray = frame.ray(scene, pixelX, pixelY, rng.nextDouble(), rng.nextDouble(),
        lens ? rng.nextDouble() : 0, lens ? rng.nextDouble() : 0);
for (float nm : wavelengths)
    scene.primary(batch, ray, nm, rng.nextInt(), RayBatch.SOLAR | RayBatch.DIRECT);
scene.trace(batch);
```

For a custom image filter use `scene.cameraRay(u, v, lens, pupilU, pupilV)`.
The film has its origin at the lower left. A primary origin must lie in
the plane through the captured eye, perpendicular to the view axis. Keep
the whole pupil in the eye's medium. `step` and `intersect` accept arbitrary
origins for other transport strategies.

## Participating media

`RayScene.open(snapshot, options)` uses the same medium coefficients as
the native camera walks. The queue passes these settings to Java
integrators when opening their scene. The following settings turn on both
dispersion switches and volume scattering.

```java
var options = new RayScene.Options(true, true, true, .025f, 63, 6, .65f, .018f);
```

| Parameter | Range | Meaning |
| --- | --- | --- |
| `fogDensity` | 0 to 10 | Scattering coefficient per block below the base plane. Zero inherits the snapshot, clear on legacy cameras. |
| `fogHeight` | −10⁶ to 10⁶ | Absolute base Y in blocks. |
| `fogFalloff` | 0.01 to 10⁶ | Height above the base at which density falls to 1/e of its base value. |
| `fogAnisotropy` | −0.98 to 0.98 | Henyey–Greenstein mean cosine. Positive values favour forward scattering. |
| `waterTurbidity` | 0 to 10 | Additional particle loading in the selected [water model](water.md#water-optics). |

The height layer occupies the air within a radius of 512 blocks of the
camera and ends 9.2 scale heights above the base. `visibility` integrates
the optical depth analytically, including rays that cross the base or
enter the sphere from outside. `step` samples the first collision by
inverting the same integral. Its event competes with water, haze and
local spray as applicable. A volume step already includes the probability
of survival. Do not apply the shadow attenuation a second time.

Local [droplet volumes](../src/main/java/dev/spectralgi/api/FogVolume.java)
share the waterfall mist field. At squared radius `r²` in ellipsoid coordinates,
the grey extinction is `peak * max(0, 1-r²)²`. The droplets scatter with unit
albedo and a Henyey–Greenstein phase function with mean cosine 0.76. A centre
ray along the X diameter has optical depth `16 * radiusX * peak / 15`. For
overlapping puffs, add optical depths before exponentiating. These volumes
belong to the captured environment and follow the scene origin. The volume
switch also controls their participation in the offline walk.

[Bubble clouds](water.md#submerged-air) use the same radial profile in
liquid water. For a bubble collision `event()` is `VOLUME` and
`bubble()` is true. `phaseG()` gives the mean cosine at the requested
wavelength. The angular distribution has a narrow forward peak. Evaluate
the phase with `scatter()` and the sampling density with `pdf()`.
Their ratio varies with wavelength and angle. A step can hit a water
particle before a bubble. `visibility` includes attenuation from both.

## Trace a batch without a queue

```java
import dev.spectralgi.SceneSnapshot;
import dev.spectralgi.api.RayBatch;
import dev.spectralgi.api.RayScene;
import java.nio.file.Path;

try (var scene = RayScene.open(SceneSnapshot.load(Path.of("lake.sgscene")))) {
    var rays = new RayBatch(1024);
    int i = scene.primary(rays, scene.direction(.5f, .5f), 550, 71, RayBatch.DIRECT);
    scene.trace(rays);
    var hit = rays.get(i);
    System.out.println(hit.event() + " at " + hit.position() + ", material " + hit.kind());
}
```

[RayScene](../src/main/java/dev/spectralgi/api/RayScene.java) takes a frozen copy of the scene on the GPU. It has its own acceleration structure and resources. Opening several copies costs VRAM. Close them with try-with-resources. The first trace can include a driver compile. The two query program variants are lazy. The scene requires no OpenGL context. Submissions are synchronous, with a single JNI call per batch and a lock separate from the live renderer and the queue.

Coordinates are in blocks relative to the floating origin. Add `scene.originX()` and `scene.originZ()` to recover world x and z. The y coordinate is absolute. Normalized film coordinates start at bottom left. Use `scene.primary` for rays from the captured eye. This selects the corrected medium and includes finite cloud transfer. For an arbitrary point use `mediumAt`, then pass the returned material word to `step`.

Read `scene.cameraMedium()` for the packed material used to start primary rays.
That value includes dry hulls, displaced water and the legacy underwater bit.
An explicit glass or ice capture takes priority over water displacement.
`scene.camera()[19]` reports water in the resolved view. The supplied
snapshot remains unchanged.

For a moved camera, call `RayScene.probeEyeMedium()` to estimate the surrounding
material. It does not modify either scene. Close the query scene, call
`snapshot.setCameraMedium(word)` and reopen for primary rays from the updated
snapshot. Check the estimate if your capture has holes or nested interfaces.
The [headless editor](extensions.md) can save a separate copy.

When an initial air ray first meets the back of solid glass or ice, the
walk can infer the incident material from that face. It uses the same
material for absorption, refraction and a reflected continuation. A face
marked as a glass-ice contact also identifies the opposite medium. This
fallback cannot recover a missing entrance when the first hit is an
opaque surface. Water may have inward-facing sheets, so an underwater
start still needs a medium record or a probe.

[RayBatch](../src/main/java/dev/spectralgi/api/RayBatch.java) holds up to 65,536 independent queries, in any order. Fill on one thread, trace, read the returned views and clear. A view expires when its source batch is cleared or retraced. Use two batches to compact continuations without retaining views. Local instance and quad indices are meaningful only within the same scene.

| Command | Contract |
| --- | --- |
| `intersect` | Closest decoded surface, without free flight or continuation sampling. Positive limit returns MISS on escape. Zero limit queries the sky. |
| `mediumAt` | Six-direction medium classification at a point. Supply the outer medium explicitly for nested boundaries. |
| `visibility` | Spectral straight-segment throughput in `segment()`. Solid refracting boundaries block a straight ray. Thin filters, absorption and volumetric transmittance are included. Zero distance means infinity. |
| `step` | One radiance event, including free flight and sampled thin filters. Can terminate at sky, absorption, surface, dielectric, thin-film reflection or volume. |
| `evaluate` | Use a caller-proposed outgoing direction at a surface or volume. Divide `scatter()` by your own solid-angle proposal. Delta events retain their discrete rules. |
| `evaluate(hit, outgoing)` | Replay a stepped surface or volume with the original sampling state. See [directional replay](#directional-replay). |
| `branch` | Replay a smooth BOUNDARY event with REFLECT or TRANSMIT using the original ray, coverage and free-flight stream. Use a forced first branch if adding both. |
| `follow` | Append the continuation with its offset origin, direction, RNG state, wavelength and nested medium state. Delta events and sampled rough boundaries preserve camera visibility. |

`LOOK` uses camera-facing foliage visibility. `DIRECT` requests a light sample and visibility test without perturbing the continuation RNG. `SOLAR` includes predicted sunlight refracted through water, glass and ice, together with the disc and nearby reflected images in air. See [the sampling strategy](transport-validation.md#glass-seen-from-either-side-in-the-spectral-walk). It reports the same mixture when evaluating a direction. The returned `ordinaryPdf` excludes this proposal, useful when choosing path survival. A provider that samples its own lights or directions can omit these flags entirely.

For surface queries, `pigment()` gives the reference selected after program edits.
`Pigment.attached(hit.material())` reports the ID stored in the scene.
`leafOptics()` retrieves the [paired profile](materials.md#backlit-leaves)
on a foliage cutout. The profile's `reflectance(nm)` and `transmittance(nm)` read
the original pair at 400–830 nm. These accessors reject `LeafOptics.NONE`.
The returned scattering value already includes the transmitted lobe and
its energy limit. Multiplying it again by this ratio would double the effect.
On a solid diffusion profile, `translucency()` returns zero. Read
`diffusionMask()` for the spatial mask at the incident texel. A masked
profile maps LabPBR blue codes 0–65 to zero and 255 to one, with the
intermediate values quantized to 8 bits. An unmasked profile returns one.
Metal texels and other material kinds return zero. The mask is independent
of profile strength, the global subsurface setting and the chart geometry.
Use `spatial()` to check whether this step actually moved the scattering
point. An intersection alone never makes that choice.

For leaf hits, `leafReflection()` and `leafTransmission()` split the
diffuse flux at the requested wavelength, before angular terms and
Fresnel. Both account for [powder on a canopy](materials.md#powder-caught-by-a-canopy).
Both return zero elsewhere. `translucency()` is the transmitted proposal
share within the diffuse lobes. The reflected share multiplied by
`reflectance()` recovers `leafReflection()`. A reflectance program on a
transmitting leaf supplies the bare diffuse budget before the pair and
the layer. For ordinary opaque surfaces the stage receives the coated
spectrum.
`reflectance()` returns the intrinsic diffuse reflectance at `nm()` after
pigment matching and any `reflectance` stage. The value is zero for a
pure interface, a conductor or a uniform procedural light.
`Pigment.reflectance(nm)` on a measured ID returns the raw quantized curve.
Use `scatter()` or `evaluate` for angular response including roughness and Fresnel.
`phaseG()` reports the mean cosine at the requested wavelength on volume events.
`naturalWater()` identifies the [molecular and particle mixture](water.md#water-optics).
`molecularFraction()` gives its molecular weight. Reconstructing a Henyey–Greenstein
lobe from that mean would give an incorrect angular distribution. Use `evaluate`
for directions drawn by your own sampler. See [colour and pigments](colour.md).

## Sampling an emissive face

`area()` on a kind-5 hit reports the sum of the areas of the two
triangles in square blocks. It includes non-emitting texels, works for
uniform lights and does not assume the face is planar. Other hits return
zero. A proposal may cover a smaller rectangle on a masked sprite. Use
`lightPdf()` for a direct sample and `lightHitPdf()` for a ray arriving
at the lamp. Dividing by the full area a second time changes the estimate.

On a textured face, the triangle's three vertex colours multiply the
atlas sample after interpolation in sRGB. The renderer evaluates the
emission mask and converts to linear light at that point. Adjacent
triangles can map to a single texel and still have different colours.
Uniform lights use the first vertex colour everywhere. The alpha bytes
reserved for medium information do not participate in tint interpolation.

For a check, sample a floor vertex with `DIRECT` under a graded lamp.
Trace back along `lightDirection()` from just above the floor on that
line. With an empty segment in air, `incident()` at the floor should
match `radiance()` at the lamp at the same wavelength. Allow for
quantization of the hit coordinates. See
[`RayQueryTest.gradedLamp`](../tests/RayQueryTest.java).

## Directional replay

With SpectralGI 0.5.0 or later, `batch.evaluate(hit, outgoing)` lets an
integrator choose a direction after seeing the sampled material or medium.
Use a result from `primary`, `step`, `follow` or another evaluation. An
`intersect` result contains geometry alone. Smooth and rough boundaries
have separate sampling rules.

The batch copies the original input before returning. You can append
several directions, even in the source batch if it has space. An in-place
trace runs all its rows again. Use a fresh batch to run only the new
directions. Each copy preserves the pupil, incoming medium, free flight,
thin filters, any spatial exit and the `SOLAR` proposal. Trace the batch
on the same `RayScene`. Clear it before replaying a different scene.
The copy survives a clear or retrace of its source. The old result view
expires as usual.

Use the original direct sample and count emission, segment throughput
and camera sources once. Replay skips the `DIRECT` shadow test.
`scatter()` and `weight()` return the scattering value. For a custom
proposal with density q, continue with `scatter() / q`. Use q in both
sides of a direct-light MIS pair. `pdf()` still describes the built-in
proposal, and `reversePdf()` is its ordinary reverse density. Supplying a
direction bypasses the native random draw, so the returned continuation
seed can differ from the original. For a direction sampled by the native
walk, continue with `follow` on the original result. For your own proposal,
draw from an independent stream and follow the evaluated result.

The [scattering slice](../examples/queries/ScatteringSlice.java) sends
181 directions through one sampled point. Pass a saved scene, normalized
film coordinates measured from the bottom left, a wavelength in nm and
optionally a graphics pack. Run from the project root with Java 21.

```powershell
$renderer = 'build/libs/spectralgi-0.6.0.jar'
$probe = 'examples/queries/ScatteringSlice.java'
java --enable-native-access=ALL-UNNAMED -cp $renderer $probe lake.sgscene 0.5 0.35 550
java --enable-native-access=ALL-UNNAMED -cp $renderer $probe lake.sgscene 0.5 0.35 550 examples/packs/temper.sgi
```

Aim at iron to inspect the film in `temper.sgi`. On a surface the first
column measures degrees from the shading normal and `scatter` includes
the outgoing cosine. In a medium zero degrees points forward. The slice
is a directional diagnostic. It does not integrate the hemisphere.

## Weights at a vertex

Let the path throughput entering a call be β. Use `scene.primary` on the initial ray.
Add the camera-only premultiplied RGB `foreground()` once, outside the wavelength integral.
Sunlight scattered by the finite cloud layer is in the spectral `aerialRadiance()`.
The moon, lightning and rainbow contributions on the finite segment remain in `foreground()`.
At each initial wavelength add `β × observer() × aerialRadiance()` before multiplying by
`segment()`. Include the wavelength estimator's usual inverse density and detector weight.
When splitting a path, account for both camera sources only once. `segment()` already includes
`foregroundT()`, the combined camera transmission. `LOOK` alone sets visibility and does
not request camera sources. An unobstructed escape returns the sky in `radiance()`
and has zero `aerialRadiance()`. When a ray reaches the sky through a thin filter,
`aerialRadiance()` includes the camera source up to the nearest filter. The sky
and key still have their own radiances and hit densities. For a fitted landscape, the camera transition at the visible edge is
already part of `foreground()`, `aerialRadiance()` and `segment()`. The event and distance
still describe the actual intersection even if `foregroundT()` is zero. A reverse connection
to the camera should include just the foreground transmission. See [daylight](daylight.md) and the [example](../examples/prism-path/PrismPath.java).

1. Multiply β by `segment()`. Use this value for local emission, direct light and continuation.
2. `radiance()` is the visible area emitter or sky and `keyRadiance()` is the sun or moon. For MIS with a previous DIRECT query, weight each separately against `lightHitPdf()` and `keyHitPdf()`. Use unit weight for a camera ray, after a delta event or after a sampled rough boundary.
3. With a positive `lightPdf()`, the direct term is β × `incident()` × `directScatter()` / `lightPdf()`. The incident light already includes the shadow segment. The competing direction density is `directScatterPdf()`. `light()` distinguishes KEY, SKY and EMITTER. A failed proposal contributes zero.
4. For a sampled surface or volume with a positive density, multiply β by `weight()` to continue. This is the scattering value including the projected cosine and any sampled spatial factor, divided by `pdf()`. A volume uses its phase function. `reversePdf()` is the ordinary reverse directional density. A complete bidirectional estimator also needs the appropriate geometric and measure conversions.
5. For a delta event, `pdf()` is the branch probability. A sampled transmission includes the radiance-mode η² factor. Forced branches also include their Fresnel probabilities. An impossible branch has zero weight. When splitting, count the camera foreground only once. A thin filter is sampled during segment traversal.
6. `observer()` is the signed linear RGB response per nanometre, including the sensor stage. With a uniform wavelength, multiply by 470. With a custom probability density per nm, divide by that density. With [WavelengthSampler](../src/main/java/dev/spectralgi/api/WavelengthSampler.java), sum all four lanes using their returned integration weights directly. The optional `wavelength` stage changes the proposal while retaining support from 360 to 830 nm. No provider is required to use the built-in sampler.
7. Apply compensated roulette to the continuation. Keep survival separate from the MIS pair unless you include it consistently in both densities. An unusually high proposal density can make a useful caustic path look inexpensive to discard. See the estimate in `PrismPath.bounce`.

A `BOUNDARY` with `roughBoundary()` is a sample-only event. On frosted glass or ice it samples the GGX microsurface and `alpha()` is the squared perceptual roughness. When `wetGlass()` is true, `alpha()` is zero. The step follows the air, liquid and glass interfaces of a [water bead](materials.md#rain-on-windows). Its `shadingNormal()` is the outer cap normal, oriented toward the incident side on a step and outward on an intersection. `geometricNormal()` remains the pane normal. Use `weight()` directly. It includes the internal random walk and the radiance factor for a transmission. `eta()` gives the incident to exit index ratio. `facetCount()` reports the number of microscopic interactions, including internal reflections. `delta()` is false. The marginal directional density and the total reflection probability have no closed-form evaluation here. The returned `pdf()`, `ordinaryPdf()`, `reversePdf()`, `scatter()` and `fresnel()` are zero. Do not divide by them or attempt an independent light connection at this event. `REFLECT` and `TRANSMIT` affect smooth boundaries only. Test `delta()` before a split, as in the example. `branch` rejects a rough boundary.

`position()` describes the incoming event. Use `origin()` for a traced continuation. It accounts for the sampled side, surface offset and any spatial diffusion displacement. The medium words in the result are the continuation state. In addition to the decoded material word, an extension can read raw albedo, F0, roughness parameter α, geometric and shading normals, coverage, translucency, pile fraction (`sheen()`), contact, texture tag, conductor and coating indices. The standalone `precipitation` call produces the premultiplied shutter layer for the selected lens. `RayScene.open(snapshot, options, lens)` enables [finite-aperture rain and snow](camera.md#rain-and-snow-through-the-lens). Overloads without a lens use a pinhole. The photo and cinema workers pass the job lens to the query scene and composite weather automatically.
