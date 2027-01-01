# Water

Use **F7 → More... → Weather and water → Water & materials**. Enable **Wind waves** and
**Wind spectrum**. Choose a mesh level for near views. The spectrum and the mesh are
independent controls. At zero wind, look for the separate effects of rain, a boat or a
fall. For an integration starting with a bare camera, enable both settings on
[Environment](../src/main/java/dev/spectralgi/api/Environment.java).

```java
environment.wind((float)Math.toRadians(24), 3.8f)
           .waves(true, 1.0f).waveSpectrum(true).waterGeometry(1).whitecaps(1.0f);
```

One block is one metre. The velocity points along positive X at zero radians and positive Z
at π/2. `waterGeometry` takes 0, 1 or 2 for flat, 8 × 8 or 16 × 16. The game enables the
spectrum by default. Older captures use their stored model. Turn off the spectrum to render
the analytic wave trains for a cheaper comparison. Disabling wind waves also disables their
displacement, impact field and whitewater.

## Choosing a photo estimator

Adaptive photos have a **Water paths** switch for both accuracy modes.
For a GPU job with a time or sample budget, the renderer checks the
camera medium and traces a 96 × 54 pinhole view of water, including water
behind glass. It decides how to trace the frame before linking the
optional modules. The survey reads geometry and material labels only. The film uses the selected aperture,
focus, shutter, wavelength distribution and full output resolution.

* Underwater, or with at least 2% water in that view, the default is
  guided camera paths. The very first iteration contributes to the film.
  Each pixel gets one path per iteration. A path still refracts,
  scatters in water and can reach a light after a caustic chain. No
  photons are merged. For a pool lit through a small gap, compare with
  the full tile selector, which can reach a rare caustic from the light.
  Turn off **Water paths** or pass `--adaptive-water off` to
  `Headless photo` for that comparison.
* Wavelength reconnection can share the work of a smooth dispersive
  crossing from air. It costs additional compilation, memory and time
  per sample. With water dispersion on, the automatic plan tries it for
  an air camera with at least 20% guide coverage. Water displacement
  rules it out. A small coverage disables that strategy only. The rays
  still use wavelength-dependent refraction. Turning off **Water
  paths** does not force reconnection.

Manual integrators, forced techniques and direct unbudgeted calls retain
their selection. The fraction of useful light paths varies between shots.
Inspect the film's adaptive report for the plan that actually ran. The
`adaptive_water` and `adaptive_canopy` fields record the requested options.

### Daylight under a canopy

The **Canopy paths** switch reuses those 5,184 rays. A dry air camera
in daylight can start with guided camera paths when at least 10% of
first hits are labelled leaves and at least 0.5% of rays have an open
line to the sky above the horizon. The survey allows less than 2%
water, less than 2% clear or stained glass and ice combined, and no
more than 1% direct emitters. Each label costs one byte. A cutout
without a leaf label does not qualify. These thresholds describe a
heuristic for selecting an estimator, not a restriction on what the
film can see.

The plan is fixed before tracing the image. It uses the same camera
sampler as a water view. A patch of foliage in front of an unusual
caustic or a tiny, bright window can still benefit from the light pass.
Use `--adaptive-canopy off` with `Headless photo` to compare. In the
native budget array the optional 40th float enables this choice.
The 39th float still controls water. Older arrays retain their behaviour.

The single-sample strict camera path uses scrambled nets when there are
no reconnection, hero control or separate disc image passes. A proposal
trained on one camera sample cannot be applied midway through the same
net. The first blocks have lengths 1, 1, 2, 4, 8 and so on. A guide
update publishes after each complete block through sample 256. Each
publication starts a new scramble. Subsequent samples use the frozen
guide. Restoring a checkpoint preserves the film and the absolute pass
and retrains the guide. It need not reproduce an uninterrupted render
bit for bit.

For controlled measurements, set an environment variable in the
renderer's process before launch. Use `SPECTRALGI_CAMERA_NET=0` for the
independent stream, `SPECTRALGI_WATER_CAMERA=0` for the regular tile
selector and `SPECTRALGI_RECONNECT=0` to disable reconnection. The
coverage thresholds are fractions in `SPECTRALGI_WATER_COVERAGE` and
`SPECTRALGI_RECON_COVERAGE`. Compare several seeds against an
independent reference at the same wall time, then report cold linking
separately. Count image iterations and paths, since they can differ.

## Water optics

**Water optics** is enabled in new game captures. It works independently of waves and
mesh quality. Old snapshots keep the original extinction and Henyey–Greenstein scattering.
Use `Environment.from(camera).naturalWater(true).snapshot()` to opt a capture in. For an
underwater live preview, pass `scene.cameraMedium` as the final argument of
`NativeBridge.renderAt`. The older `render` call still accepts the submerged flag and
assumes reference water. A wave crossing the eye can replace the input material with
air or with the water under that crest.

### What is measured

[Pure-water data](../native/transport/pure_water.h) uses the absorption and molecular
scattering columns `a_w` and `b_w(B)` of [NASA Ocean Optics Protocols, revision 4,
volume IV, table 1.1, erratum 1](https://oceandata.sci.gsfc.nasa.gov/files/resources/docs/technical/volivch1err1.pdf#page=3).
Units are inverse metres. The renderer interpolates linearly over 360–750 nm. Beyond
750 nm it joins the previous infrared absorption tail and extrapolates scattering as
λ⁻⁴·³². A resolved airborne drop only uses the clear absorption term.

The [angular distribution](../native/transport/aquatic.cuh) combines

- molecular scattering proportional to `1 + 0.835 cos² θ`, normalized over the sphere,
  following the [water scattering model](https://repository.library.noaa.gov/view/noaa/31866/noaa_31866_DS1.pdf#page=2)
- a forward-peaked Fournier–Forand phase function with relative index 1.10 and slope
  3.5835, the [Mobley, Sundman and Boss fit](https://misclab.umeoce.maine.edu/documents/Mobleyetal2002.pdf#page=3)
  to the [Petzold average particle data](https://www.oceanopticsbook.info/view/scattering/petzolds-measurements)

These are scattering angle distributions, with θ = 0 along the incident ray. The
particle-only backscatter fraction is 0.01831268 and the mean cosine is 0.929963.
Using a single HG lobe at the same mean cosine would change both the forward peak
and the amount of light sent back to an observer.

### What the biome controls

The game palette is an artistic constraint. It cannot determine real water chemistry.
For a medium with the original palette absorption `(r,g,b)` and a turbidity control
`T` (0.012 m⁻¹ in live mode, adjustable in photo mode), the model is

```text
neutral    = 0.008 (r/0.30 + 2 g/0.085) / 3
dissolved  = max(0, b − 0.00635 − neutral)
particles  = T sqrt((g/0.085) (b/0.045))
absorption = a_w(λ) + neutral + dissolved exp(−0.014 (λ − 440))
scattering = b_w(λ) + particles (550/λ)
```

λ is in nanometres. Even a turbidity of zero leaves molecular scattering. Disabling
photo-mode volumes keeps absorption alone. The `water` graphics stage can replace either
total coefficient and preserves the molecular to particle ratio. Adding `phase` replaces
the angular distribution with the program's HG lobe. The RGB walk samples the profile
at 610, 550 and 460 nm. The packet and offline walks use each actual wavelength.
A water volume keeps the tint at entry until it exits. There is no horizontal chemistry
field or inelastic fluorescence.

### Direction sampling

The [table generator](../tools/spectrum/particles.py) tabulates the cumulative probability
of a cone in `q = sin²(θ/2)`. A rational quadratic spline matches both the CDF and its
derivative at each knot. Use its analytic inverse for sampling and its derivative
divided by 4π for evaluation. The first interval below `q = 2⁻²⁴` (about 0.028°)
has a finite linear density in q with the same integrated mass and right endpoint
slope. Evaluating q from a squared chord avoids subtracting two nearly equal numbers
in the forward peak.

The shared proposal mixes the two normalized lobes in their 550 nm scattering ratio.
The actual density at each wavelength uses its own ratio. Path throughput includes
`phase(λ) / proposal`. Direct lighting, equiangular lamp samples, photon beams, light
and eye subpaths, reconnection and [external integrators](ray-queries.md) use the same
measure. A scattering sample can therefore have a weight other than one.

To reproduce the checks, run

```sh
python tools/spectrum/particles.py --check
python tools/qa/validate.py native --only water_particles
python tools/qa/validate.py gpu --only WaterPhaseTest
python tools/qa/validate.py gpu --only WaterTintTest
```

[The native check](../tests/native/water_particles.cpp) integrates the interpolant
and compares its derivative and inverse to independent double-precision expressions.
[WaterPhaseTest](../tests/WaterPhaseTest.java) checks a column with a known depth,
sample/evaluate replay, attenuation, the angular moments and shader overrides.
[WaterTintTest](../tests/WaterTintTest.java) changes the camera medium without moving
the camera to test extinction, film reset and transport across backends.

## Wind waves

The input to [spectrum.cuh](../native/sea/spectrum.cuh) is a speed, heading and amplitude.
The starting point is the [JONSWAP spectrum](https://airsea.ucsd.edu/wp-content/uploads/sites/10/2019/10/Jonswap-Hasselmann1973.pdf#page=31)
with γ = 3.3 and a [finite-depth transfer function](https://bpb-us-w2.wpmucdn.com/sites.udel.edu/dist/0/7241/files/2018/03/CACR-91-06-21vb8ad.pdf#page=13).
We discretize the variance in wave number space. For angular frequency ω and wave number k,

```text
ω²       = (g k + σ k³) tanh(k h)
Φ        = tanh²(k h) / (1 + 2 k h / sinh(2 k h))
P(k, θ)  = S(ω) Φ D(θ, ω) (dω/dk) / k
```

The last factor converts frequency and direction to a Cartesian lattice. The directional
distribution combines two normalized half-angle cosine lobes. The sharper lobe dominates
near the spectral peak. We use an effective depth of 4 m and fetch of 3,650 m, attenuate
the short-wave tail, scale amplitude by 0.59 and fade out calm winds below 2.5 m/s. These
choices give small waves on a sheltered Minecraft coast. They are artistic parameters.
A local stencil measures room around each water column and attenuates long waves near land.
It does not solve for wave refraction by a changing seabed or for currents.

Following the [Fourier construction of a water surface](https://jtessen.people.clemson.edu/reports/papers_files/waterslides2001.pdf#page=20),
three 128² periodic grids cover 109 m, 25 m and 6 m. Their first common translation is
16,350 m. Complementary windows split **power** across overlapping bands. Each signed
travelling mode has independent Gaussian real and imaginary coefficients and contributes
the real part of its inverse transform. The coefficient variance per component already
includes the cell area. A second conjugate contribution would double-count that power.
Frequencies are rounded to the nearest cycle per 86,400 s. The phase error rate is at
most π / 86,400 rad/s. Changing wind reweights the same random realization.

[CUDA passes](../native/sea/transform.cuh) evolve the coefficients, transform rows and
columns and pad the periodic borders. A fourth short-wave tile supplies a filtered height
for the vertex grid. The inverse spline response compensates for the main lobe of the
cubic reconstruction filter. The [surface evaluator](../native/sea/surface.cuh) takes
first and second derivatives of the same height field, including the spatially changing
shelter and a smooth freeboard limit. A block can rise or fall by up to 0.109 m. At the
shore and the edge of the mesh there is a separate geometric fade to keep adjacent triangles
joined. Optical normals retain fine ripples that are too small for the mesh.

The interactive renderer [filters distant water](../native/sea/filter.cuh) using up to
four taps along the elongated footprint and eight levels of slope moments. It maps
unresolved slope variance to GGX width by matching the median squared radius. This is an
approximation for coarse terrain. Reference and photo paths evaluate the continuous spline
at each sample. The far landscape still represents water by a single shaded surface.
Use full terrain detail for underwater subjects and close-ups.

### Updating water in a live scene

A newly loaded scene uses a static top-level acceleration structure.
A subsequent change to the water surface with the same topology allows
the renderer to build an updatable instance structure. While only the
water vertices move, the water mesh and its enclosing bounds can be
refitted in sequence. A new window, changed instance list, compacted
child, different handle or terrain edit requires a full build. A frozen
view reuses its existing structure. Offline frames keep the original
construction path. Use `SPECTRALGI_WATER_IAS=0` for a full top-level
build on each wave change and compare the depth with `WaterGeometryTest`.

## Grazing views

Smooth water uses the [same reciprocal interface](../native/transport/wave_frame.cuh)
in the RGB preview, wavelength walks, light and photon paths, and ray queries.
For a geometric normal **g** and a finer optical normal **n**, ordinary
reflection can send a ray back under the triangle. Locally switching to
the face normal can send the reversed ray to a different direction.
Rejecting all such pairs left black streaks near the waterline.

The interface maps both incident and outgoing directions between the
geometric and optical hemispheres. The transform leaves most directions
unchanged. It modifies a strip next to each tangent, and is invertible.
In the plane of the two normals let α be their angle. Leave the component
perpendicular to that plane alone. Use a signed tangent coordinate x
on the remaining circular arc, whose radius is r. From either end of the
arc take z = 1 − |x| / r and β = atan(3 tan α). For angles below β,
use the rational map

```
k = 1 − cos β
R = (1 − cos(β ± α)) / k
D = sin(β ± α) / sin β
A = R² / D
B = (R / D − 1) / k
z' = A z / (1 + B z)
z  = z' / (A − B z')
```

Choose the plus sign on the tangent towards **n**. At k this agrees
with the unmodified physical direction in value and first derivative.
The projected-area derivative H is A / (1 + B z)² inside each strip.
In the interior H is (w · **n**) / (w · **g**) for a direction w leaving
the surface. Importance transport multiplies by H(in) / H(out).
Both RGB photons and spectral light paths use the same adjoint. The
RGB path reuses the bounded normal of its interface solve.
Fresnel and Snell are evaluated in the optical frame. The same map
applies after reversing both normals for transmission. A soft limit
starts at **g** · **n** = 0.8 for extreme slope disagreement. Analytic
manifold and reconnection proposals only cover the interior. Ordinary
continuation sampling retains support in the strips.

This is a model for sub-triangle slopes. It does not trace actual
self-occlusion between individual capillary waves. The geometric mesh
handles resolved occlusion. A ray-query extension should use the returned
direction and weight rather than recompute the direction from the normal.

## The reflected disc in the live RGB camera

The camera separates a reflection of the sun or moon at a clear water
surface, including one seen through a parallel pane. Its reflected walk
excludes the key disc on escape. A dedicated light sample supplies this
term, using the Fresnel factor of the same water interface. The light
has perpendicular irradiance E and solid angle 2πδ, with δ = 1 − cos θ
for angular radius θ. Evaluating the entire irradiance at the centre of
the disc makes the reflection too narrow. At grazing angles this can
turn a moving highlight into a handful of very bright pixels.

[The RGB filter](../native/live/water_glint.cuh) averages the GGX
distribution over the light. For directions **v** to the eye and **l**
to the source, set **h** = normalize(**v** + **l**) and μ = **v** · **h**.
The differential of this map takes a circular light to an ellipse in
the tangent plane of **h**. Its in-plane angular scale is 1/2 and its
transverse scale is 1/(2μ). This anisotropy matters near the horizon.
The squared radii in units of the squared GGX width α² are

    A = δ / (2 α²)                 B = A / μ²

Here α = 0.0025. Project the normal offset onto the same axes to get
squared coordinates X and Y. Their sum is (1/α² − 1) |**n** × **h**|².
The cross product retains offsets that a rounded cosine loses.
The remaining integral is the mean of (1 + x² + y²)⁻² on the ellipse.
The divergence of (x,y) / [2 (1 + x² + y²)] equals that integrand.
Parameterizing the boundary by (√X + √A cos φ, √Y + √B sin φ) gives
one positive root t and the following mean distribution.

    1/t + X/(t+A) + Y/(t+B) = 1
    u = t/(t+A)                   v = t/(t+B)
    D = 1 / [π α² √((t+A)(t+B)) (1 + X u² + Y v²)]

At the centre t = 1. As the source shrinks to a point t tends to
1 + X + Y and D tends to the original GGX distribution. The first
moments move the visibility ray toward the mirror direction by fractions
1 − u and 1 − v on the respective axes. Cloud extinction and geometric
occlusion still use a single ray. The filter approximates visibility
at a partially obstructed limb, and the local angular projection loses
accuracy close to tangency.

For a textured moon, [the phase cache](../native/atmosphere/lunar_glints.h)
fits eight circular patches to the lit region in equal-area coordinates.
Each patch carries the flux, centroid and mean squared radius of its
cluster. The water shader sums their contributions before roulette.
The sky image, general light sampling and spectral camera paths keep the
full phase map. The [numerical test](../tests/native/water_glint.cpp)
integrates the spherical disc directly, and the
[GPU test](../tests/GlitterTest.java) measures concentration, angular
diameter and the movement of the bright side across the reflection.

## Finding the sun below a folded wave

At a scattering event, the underwater walk can propose a ray towards
the image of the solar or lunar disc. A local inverse of Snell's law
maps the two tangent directions of the disc to an ellipse in slope
space. The Jacobian includes the two slopes of the intersected triangle
on a displaced mesh. Under a packet of wavelengths, the ellipse also
stretches along the derivative of the refracted direction with respect
to relative index. The scene still decides which paths actually emerge
towards the source.

A steep wave can make several disjoint images. The offline camera walk
can [rank eight candidates](../native/transport/water_candidates.cuh)
from the existing narrow and broad proposals. It predicts the elevation
of the water, samples the wave normal and compares the emergent direction
in air with the finite disc. Tangential wavevectors avoid an inverse
Jacobian at a fold. With dispersion, a match at any active wavelength
can raise the score. The method does not shrink the disc, blur a caustic
or discard the other wavelengths. It bypasses mirror, glass and sheet
guides, manifold sampling and photon connections.

The proposal choice uses a random rotation of eight strata. Each
candidate has the original marginal distribution. Given the set and
scores, the selected index has probability

```
p_i = (5/32)/8 + (27/32) score_i / sum(scores)
```

A zero total gives a uniform choice. The selected continuation is scaled
by 1/(8 p_i). Its conditional expectation is the arithmetic mean of
the eight potential continuations, without assuming independence.
The ordinary mixture PDF still includes the BSDF or phase proposal.
Only the selected ray traverses the scene. Its intersections, visibility,
Fresnel probabilities, transmission and any further scattering use the
full transport model.

Use [FoldedSunTest](../tests/FoldedSunTest.java) for the isolated tanks
and [the comparison tool](../tools/bench/packets.py) with
`--test fold-only` to isolate the ranking step. `--test displacement`
isolates the mesh Jacobian and `--test fold-mesh` evaluates the combined
change. The live renderer uses the cheaper direct proposal.

## Reflections seen through air

A patch of mist above the bank can see several images of the sun and
each one can be smaller than the cone of incident light. The
[reflection guide](../native/shore_sun.cuh) estimates the water level
along the reflected direction. With the wind spectrum enabled, the
variance of the modal slopes sets two widths along and across the wind.
Rotating these into the plane of incidence introduces a shear. The
sampler uses this shear to aim an elliptical GGX distribution. Its PDF
undoes the shear before evaluating the slope density. The determinant
is the product of the widths. The visible normal still comes from the
wave field, including swell, capillaries and local disturbances.

For scattering in air within six metres of the surface, offline PT and
reference walks can also propose a ray from the projected image of the
disc. A surface hit uses the cheaper elliptical distribution. The same
[local solver](../native/solar_footprint.cuh) that handles refraction
takes a signed height and solves the reflection boundary condition from
above. A failed projection leaves the broad lobe and the ordinary
scattering distribution. Even a successful projection keeps both,
since several crests can send light to the same point.

Reconstructed play skips this projection by default. In a raw reference
view the [RGB walk](live-spectrum.md) can also retain three channels
on reflection from its first smooth dispersive boundary. A refracted
ray still selects a single channel. See [transport validation](transport-validation.md)
for the effect on outliers, including a second camera with very little
benefit.

When mist scatters the camera path, the reflected solar direction can
intersect a lake beyond the last surveyed column. In an independent
photo path, try the atlas's candidate pool elevation if the projection
missed the entire atlas. A known dry column stays dry. The real ray
still has to intersect water and leave it in the direction of the
key light. A false prediction costs samples but contributes no
invented lake. This policy changes only the continuation mixture.
It does not change the grid, the wave field, visibility or atmospheric
attenuation. Use `--test distant-mist` in [packets.py](../tools/bench/packets.py)
with an independent PT camera to compare the two policies. See
[the harbour test](transport-validation.md#mist-beyond-the-surveyed-water).

### A direct reflection in the camera

The independent GPU photo walk also separates a small, bright sun or
moon reflected once by clear water. It assigns two, four or eight
film and pupil samples to that path in a band around the geometric
reflection. The [camera code](../native/transport/key_images.cuh) uses
wave slope statistics and the lens to choose a budget before tracing.
Each ray must reach a smooth air-to-water face and reflect directly
into the light. Both segments have their own visibility and optical
depth. Each wavelength has its own Fresnel weight when dispersion is on.

The regular walk covers scattering, foam, intervening glass, submerged
views and multiple reflections, and all paths outside the band. It also
covers the reflected source when using an artistic radiance clamp.
Compare schedules with `--test water-image` in [packets.py](../tools/bench/packets.py).
See the [film and harbour measurements](transport-validation.md#water-as-a-camera-mirror).

## Breaking crests

**Whitecaps** controls the area of whitewater on a wind sea. Try open
water at 14 m/s with unit wave height. Reducing the wind below 3.87 m/s
stops this effect. Waterfall foam is independent. Old scenes and bare
environment records have zero whitecap strength. The game sets it to 1
by default, with a range of 0 to 3. The wind slider describes the base
wind. Rain and thunder add up to 4.5 and 5 m/s, respectively.

We use a [vertical acceleration indicator](https://journals.ametsoc.org/view/journals/phoc/13/8/1520-0485_1983_013_1505_otfowb_2_0_co_2.xml)
on the incoming sea. Applying the open-ocean threshold directly would
miss almost every crest on these sheltered, height-limited waves.
For a signed mode of the free surface, the indicator at age τ is

```text
ω² / g × Re[ H(k) exp(i(k·x − ωt + (ω − k·v)τ)) ]
```

Here v is an artistic surface drift of 2.5% of the wind velocity.
The four ages are 0, 0.275, 0.55 and 0.825 seconds. Packing the real
and imaginary parts of a transform with two independent real fields
requires the coefficients at k and −k. The CUDA passes share the height
transform's scratch buffer and use 768 KiB of extra persistent storage.
All three bands are interpolated at the same location, sheltered and
summed **before** thresholding. Roofs suppress this source of foam.
The local height map represents the top water body in each column.

The [area estimator](../native/sea/breakers.cuh) combines a smooth onset,
a short-lived trail and an advected bubble pattern. Its history is finite
and analytic. A jump in film time needs no warm-up. **Whitecaps** and
waterfall foam share one scattering closure. If their fractions are A
and B, the clear area for reflection and refraction is (1−A)(1−B).
The live camera splits out this diffuse start. Offline walks choose
the covered or uncovered branch stochastically. In both cases the
clear area also enters the corresponding connection estimator.

Each crest claims only the area left by newer ones. The four retention
factors are 1, 0.78, 0.44 and 0.18. Older patches break into strands and
expose more of the water between them. In the white area the spectral
diffuse albedo is

```text
R(λ) = R₀ exp(−sqrt(0.0103 m × a_water(λ)))
```

The 10.3 mm scale and fresh value of 0.36 use the whitecap fit of
[Dierssen 2019, Equation 8](https://www.frontiersin.org/journals/earth-science/articles/10.3389/feart.2019.00014/full).
The absorption coefficient comes from the same pure-water table as the
submerged paths. For the older ages we use 0.262, 0.190 and 0.139, and
for the dense waterfall layer 0.55. These four values are modelling
choices. Overlapping patches mix by visible area. The RGB approximation
integrates the spectrum under equal-energy illumination. A 64 m periodic
pattern in drifting coordinates carries the bubbles across section borders.

At unit amplitude the calibration target is the threshold power law for
U₁₀ in [Schwendeman and Thomson, Table 2](https://faculty.washington.edu/jmt3rd/Publications/Schwendeman_Thomson-2015-whitecapcoverage.pdf#page=10),
2.81 × 10⁻⁵ max(U₁₀ − 3.87, 0)^2.76. For this application the game wind
stands in for U₁₀. Above 14 m/s we use 14 + 4.5 tanh((U₁₀ − 14)/4.5)
as the input to limit coverage. This is an art choice for storm
conditions. Actual coverage varies with the wave realization and shelter.
This crest model does not simulate overturning or transport of foam by
the Minecraft server. [Submerged air](#submerged-air) has separate controls.

## Local disturbances

Nearby impacts inject a velocity impulse into the [connected water cells](../native/ripples.h).
Dry edges reflect the disturbance. A [Chebyshev approximation](../native/dispersion.h) acts on
the grid Laplacian to evolve a gravity–capillary wave at the captured age, without a time-step
history. Each frame or snapshot contains up to eight impulses. Sloping water follows
the flow direction of the block mesh. Falling water
contributes [foam](../native/cascades.cuh), [droplets](../native/spray.h) and
[mist](../native/mist.cuh). These are local optical and geometric effects. The mod leaves
block updates, collision and the server water simulation intact.

The initial impulse occupies the centre block plus a two-cell spline margin.
Each application of the five-point wave operator expands that support by
at most one row. Projection visits the union of the rows for each group of
eight terms. Both operations preserve the original summation order within
a cell. Reusing a height tile requires identical impact age, strength,
position, connected depths and water level in that output slot. Its anchor
is rebound relative to the current camera even during a pause. A dropped
event can move a cached basis to a different slot without moving its
previous output.

[The ripple test](../tests/native/ripples.cpp) compares every cell and mode
to a full-grid calculation and replays seek, swap, power and origin changes
against freshly constructed fields. A Windows MinGW GCC 11.5 run with eight
active splashes gave the following CPU costs in ms per update. The advancing
sequence sampled 192 times after warming the spatial basis. The pause
repeated the same eight ages 100 times. The checksums of the height fields
agreed across implementations in all four cases.

| Eight impacts | Previous | Current | Current | Previous |
| --- | ---: | ---: | ---: | ---: |
| Advancing, open water | 2.204 | 1.629 | 1.651 | 2.380 |
| Advancing, shore and shoal | 2.172 | 1.593 | 1.648 | 2.356 |
| Paused, open water | 2.371 | 0.023 | 0.022 | 2.093 |
| Paused, shore and shoal | 2.363 | 0.021 | 0.024 | 2.144 |

### Moving hulls

A small boat applies a distributed pressure to the surface. The wave left
after a turn depends on where the boat was, its speed and how much time has
passed. A stationary boat stops adding pressure. Waves already in flight
continue to propagate. [BoatTrail](../src/main/java/dev/spectralgi/BoatTrail.java)
keeps 42 game ticks in world coordinates. A shot stores up to eight positions
relative to its own floating origin, their spacing, the waterline, age and gain.
This channel is separate from the eight short-lived point disturbances.

The [pressure response](../native/hull_response.h) follows the convolution in
[Gierczak-Galle et al., Eq. 8](https://arxiv.org/pdf/2005.00857) with a finite
depth correction. For the role of depth, see
[Pethiyagoda et al.](https://arxiv.org/abs/1702.06275). For horizontal wavenumber
`k`, water depth `h` and elapsed time `s` the kernel applied to a pressure head is

```text
omega² = (g k + 0.0000725 k³) tanh(k h)
G(k,s) = -g k tanh(k h) sin(omega s) / omega
```

The zero spatial mode vanishes. We apply an empirical decay
`exp(-(0.34 + 0.003 k²) s)` and smoothly taper ages from 1.6 to 2.1 seconds.
An elliptical Gaussian has standard deviations 0.48 m along the path and
0.26 m across it. Peak head is `gain × 0.19 v² / (v² + 3)` metres with
speed `v` in blocks per second. These are art parameters fitted to the scale
of a Minecraft boat. No change is made to the boat's speed, draft or controls.

[Hull](../native/hull.h) places the moving loads on a 26 × 26 block domain
with four cells per metre. The solver uses a monotone cubic path with two
Gauss points per integration span. Spans split in distance and time.
For each time sample, the pressure pattern contributes to polynomial
coefficients of the response on the [wet-cell graph](../native/shore_graph.h).
One backwards Clenshaw recurrence evaluates the sum for all positions.
The graph has a reflecting shore and matches variable-depth wave speeds
at one reference frequency. The cubic height lookup also supplies slopes
and second derivatives to refraction paths.

For the moving pressure field, the reference depth of the graph is
fixed at 2 m in mixed water. Each part of the footprint uses its local
bed depth `h`. Given a local edge coefficient `a(h)` and graph eigenvalue
`L`, the source evaluates the dispersion kernel at `k = sqrt(L / a(h))`.
This is exact for an infinite constant-depth neighbourhood up to the
grid approximation. In mixed water the model accounts for refraction
with harmonic fluxes at cell faces, matching the phase speed at 5.5 rad/m.
It cannot resolve the full depth-dependent flow at a sudden drop. In a
uniform basin the graph is unscaled and evaluates the kernel at the common
depth. Repeated depths reuse the same response tables.

The backwards recurrence starts on the rows touched by the pressure
footprint. Each application of the five-point operator extends the support
by at most one row in each direction. Cleared storage outside that region
stays zero. The east and south edge weights occupy two contiguous arrays,
so adjacent cells can be evaluated together without reassociating the
four flux terms. Pressure and entrained air use the same Gaussian routine.
It range-reduces the exponent on a 1/64 grid, computes the remainder
in double precision and calls the original exponential near a float
rounding boundary or outside the footprint interval.

A CPU replay on Windows (MinGW GCC 11.5, 288 updates per run) measured
the following warm times in ms/update. Each pair brackets two runs of
the current implementation with two runs of the preceding implementation.

| 104 × 104 wet grid | Previous | Current | Current | Previous |
| --- | ---: | ---: | ---: | ---: |
| Uniform basin | 1.577 | 0.446 | 0.446 | 1.572 |
| Barrier | 2.056 | 0.607 | 0.609 | 2.062 |
| Mixed depth | 2.082 | 0.660 | 0.655 | 2.116 |

In a separate [live replay](live-spectrum.md#headless-timing) at 1600 × 900
(DLSS Quality, balanced spectral, one pass, 48 warmup draws, RTX 5060
Laptop), the two pairs of runs reduced mean wall time by 6.8% and 3.1%
during a 189-step boat turn and by 15.9% and 3.5% on a 150-step dive.
The scatter between runs is large. Those figures include scene preparation
and the entire synchronized renderer. They do not isolate the solver.

Only one nearby boat is tracked, within 24 blocks of the eye. Strong jumps,
a change of vessel, loss of a water surface or a long observation gap can
interrupt the trail. History is bounded to a 20-block span and speeds up to
12 blocks/s. There is no simulation of hull displacement at rest, breaking
ship waves, turbulence or a wake stretching to the horizon. The local
linear wave model is most useful in lakes and ports.

[The extension API](extensions.md#driving-a-boat-wake) can set the same history
on a synthetic shot. A saved frame is self-contained for rendering and seeking.

### Air behind a moving boat

[Measurements of air entrainment by bow waves](https://authors.library.caltech.edu/records/ccesr-ta884)
describe the role of plunging water at the bow and the intermittent nature
of bubble formation. The hull model uses that observation qualitatively.
It makes no prediction of entrained volume. The parameters below are art
controls for a small boat moving at Minecraft speeds.

At every pressure integration point, [Aeration](../native/hull_air.h)
deposits two streaks 0.52 m to either side and 0.38 m forward, plus a weaker
streak 0.6 m aft. Deposition is proportional to distance travelled with a
smooth onset from 1.25 to 4 blocks/s. The side streaks fan out an additional
`0.87 (1 − exp(−2.25 s))` metres after `s` seconds. Their widths increase
as the air dissipates. The input uses the same age taper, hull gain and
connected water cells as the pressure source. The map stores four moments
per cell including total weight, age and a horizontal displacement vector.

At a water hit [the shading code](../native/sea/breakers.cuh) traces the
bubble texture back along this drift. Overlapping contributions saturate
as `1 − exp(−optical thickness)`, modulated by patches of different sizes.
This area mixes with the wind and waterfall foam without double counting
the overlap. It changes the BSDF seen through the camera, in reflections,
from below and by light paths. The surface area calculation is independent
of the [entrained air](#submerged-air) and the [spray](#airborne-droplets).

`whitecaps = 0` clears the surface layer while preserving the hull waves.
Stopping the boat lets both fade out. Seeking a shot reconstructs both
from the same history without stepping through earlier frames.

### Submerged air

In Water & PBR, try **Fall bubbles** or **Wake bubbles** at 1.
Both default to zero. Keep waves enabled, plus waterfalls for falls or
water interactions for hulls. These switches leave surface foam, airborne
spray and the normal water coefficients alone. A snapshot needs the
exposed water faces or the boat's recorded path to reproduce that source.
For a tank without either, add a [custom field](extensions.md#air-in-water).

[Source reconstruction](../native/entrainment.h) places a persistent
core below each metre of the falling sheet. Two offset parcels penetrate,
spread downstream and rise. The wake integrates three streaks along the
hull history with a smooth onset between 1.25 and 4 blocks per second.
Parcels spread and lose weight with age. Their centres must fall on wet
cells. A nozzle, a breaking crest and a Minecraft waterfall have different
entrainment rates. The shapes and strengths here are artistic choices.
The separation of an impact core from a dispersed cloud draws on work on
[plunging jets](https://www.sciencedirect.com/science/article/pii/S0301932225001168).
There is no pressure solve, bubble coalescence or feedback to the boat.

Each ellipsoid has a compact quartic extinction profile. A separate
hierarchy skips empty space. Along a liquid segment, air inclusions and
the surrounding water compete for the first scattering event. Shadow
transmittance includes both optical depths. The bubble scatters without
absorbing. The intervening water still absorbs and colours the light.
An ellipsoid extending into glass or air cannot cause an event there.

The [offline table generator](../tools/spectrum/bubbles.cpp) uses the
[embedded sphere convention](https://miepython.readthedocs.io/en/latest/01_basics.html#embedded-spheres).
At vacuum wavelength λ, the size parameter is 2πr n(water)/λ and the
relative index is 1/n(water). The assumed number distribution is lognormal
with median radius 45 µm and log standard deviation 0.45, truncated at
12 and 200 µm. Weighting by cross section gives the ensemble phase.
[Zhang et al.](https://aslopubs.onlinelibrary.wiley.com/doi/10.4319/lo.2002.47.5.1273)
describe the enhanced side scattering of natural bubble populations.
The particular size distribution here is a model. Dirty interfaces,
non-spherical bubbles, polarization and dependent scattering in dense
froth are outside its scope.

The [sampler](../native/transport/bubbles.cuh) uses the squared chord
q = |ωᵢ − ωₒ|²/4. This preserves small angles where a float dot product
can round to one. The 446 knots concentrate under the forward diffraction
peak. Each wavelength integrates to one per sphere and interpolation
preserves that property. The sampler inverts a common distribution over
all 13 spectral samples. Each lane evaluates its own density divided by
the actual proposal. The stored mean cosine is diagnostic only.

### Dry interiors

The entity collector reads untextured water masks from the game as it
captures a model. [WaterPatch](../src/main/java/dev/spectralgi/WaterPatch.java)
checks that all six faces describe one cuboid, then stores the centre
and three half-edges with the rest of the moving geometry. Its position,
bank and yaw follow the rendered hull. A malformed or absent layer supplies
no mask. The boat patch lies above the waterline. The collector extends
its vertical half-edge by 0.32 m to span the freeboard and trough, keeping
the horizontal footprint.

[Water exclusions](../native/water_mask.h) are tested at water hits. The
record itself has no visible triangles. A shadow or reflected ray can only
see the exclusion if it can also see the corresponding entity. Using the
actual water bounds in the top-level acceleration structure lets opaque
sections away from any boat keep their fast path. Embree uses the same
inside test in its intersection filter. Medium probes vote on the continuous
liquid boundary, then apply the exclusion at the query point. An eye in
the dry volume starts in air. An eye under the keel stays in water even
when the only dielectric vote comes from the hidden surface above it.
A live primary probe ignores secondary-only boats. Glass and ice retain
their own medium. [WaterGeometryTest](../tests/WaterGeometryTest.java)
covers these points across a moving origin and levels 0, 1 and 2.
A recording made before the game supplied these records keeps its old
geometry. Use the [API](extensions.md#dry-volumes) to add a volume to an
authored scene.

### Airborne droplets

[Surface impacts and moving hulls](../native/impact_spray.h) feed the
same [parcel renderer](../native/spray.h) as waterfalls. A deterministic
birth phase selects a point on a bow shoulder. The pressure path is
evaluated at that earlier time to get the launch position and velocity.
A turn after launch cannot drag a water drop around with the boat.
A localised impact instead emits a short radial burst. The vertical
trajectory follows gravity, with a small wind contribution to the initial
horizontal velocity. Positions, radii and velocities are reconstructed
from the shot. Birth and current positions must be over connected wet cells.
This is an artistic launch model without fluid feedback or a spray volume.

Resolved drops have a refracting entrance and exit. Very small drops use
a rough surface to keep the ray offset from exceeding the thickness of
the drop. The offline subdivision level is independent of the camera.
Live rendering reduces subdivision with distance. Set `spray(false)` after
`waves` and `cascades` to turn off the parcels without affecting surface
foam, impact waves or the pressure wake.

### Rain on water and puddles

Try a sheltered pool beside an open one at zero wind. Look for small overlapping
rings in reflections, then increase thunder. The [drop distribution](../native/rainfall.h)
is shared with the precipitation pass. Visible streaks represent projected area.
The perturbation on water depends on impact momentum. We integrate the downward
flux times the squared momentum up to 6 mm diameter, relative to a 2.8 mm drop.
Dividing by the 32 simulated impacts per square metre per second and taking
the square root gives an amplitude independent of the number of visible streaks.
Positions and ages come from the world cell and film time. A roof occludes the
impact field even on the trough of a displaced wave.

Each [packet](../native/sea/showers.cuh) has a short crater delay and separate
phase and group speeds from the gravity–capillary dispersion relation. Its
central wave number spans 176–224 rad/m. Cylindrical spreading and an effective
viscosity of 7.28 mm²/s attenuate the disturbance. The reference crest reaches
roughly 0.1 mm at 0.8 s, 13–14 cm from impact. These are scales fitted to
[laboratory ring waves](https://pure.tue.nl/ws/files/1414355/Metis133016.pdf#page=6).
See also the [drop impact experiments](https://doi.org/10.1017/S0022112088003301).
Individual streaks and wave packets sample the population independently. The
model omits detailed crown and crater geometry. The slope and its spatial
derivative use the same phase, envelope and fade for refraction and light paths.

## Checks

Run these from the repository root after building. The optional last check needs NumPy,
a CUDA driver and the packaged device module.

```powershell
python tools/qa/validate.py native --only ocean --only waves --only whitecaps --only wave_frame --only showers --only hull --only ripples
python tools/qa/validate.py java --only dev.spectralgi.WaterPatchTest
python tools/qa/validate.py gpu --only WaterGeometryTest --only WhitecapTest --only GrazingWaterTest
python tests/reference/sea_transform.py build/libs/spectralgi-0.6.0.jar
```

- [hull.cpp](../tests/native/hull.cpp) compares every Neumann mode of
  a straight wake with a double-precision Simpson integral. Relative L2
  errors were 0.0002541 in 0.135 m and 0.0003093 in 2 m of water.
  The same test covers reflection, disconnected pools, turning, simultaneous
  point impacts, rebase and stopping. At 5 m/s, the surface area covered
  by bubbles dropped from 0.8355 m² to 0.1689 m² after 0.84 s.
- A 0.1 mm step moved the simulation window across a deep cell 13 m from
  its centre. Using the greatest depth everywhere had changed nearby heights
  by up to 34.585 mm at 4.2 m/s in 0.135 m water. Local source kernels
  reduced this to 0.007 mm. Across six depths and two speeds the largest
  difference in the central 20 × 14 m was 0.0891 mm. The finite boundary
  still reflects long waves at the edge of the patch.
- [WaterPatchTest](../tests/WaterPatchTest.java) checks 4,096 cuboids and
  malformed masks. [WaterGeometryTest](../tests/WaterGeometryTest.java)
  also runs with `-Dhull=true`. A 3 × 2 m rotated exclusion across a section
  boundary exposed exactly 682 pixels after the 3 × 3 nearest-depth pass
  at 128 × 76. Both the GPU and CPU measured 1.99999 green at an exposed
  emitter versus 0.89195 through water. The result holds for flat and
  displaced geometry.

- [showers.cpp](../tests/native/showers.cpp) checks the drop integral, propagation,
  shelter, zero wind and translation of the rendering origin.
- [wave_frame.cpp](../tests/native/wave_frame.cpp) checks 500,000 random pairs, a numerical
  projected derivative and a two-sided furnace. [GrazingWaterTest](../tests/GrazingWaterTest.java)
  replays forced branches across a water sheet on the GPU.
- [ocean.cpp](../tests/native/ocean.cpp) evaluates an independent direct DFT. At 3.8 m/s,
  heading 0 and unit amplitude, 14,654 active signed modes give 0.01723 m RMS modal height.
  It checks normalized directions, partition of power, dispersion, the day boundary, spline
  derivatives, the shoulder and a 1,024 m origin shift near the map limits.
- [sea_transform.py](../tests/reference/sea_transform.py) compares the packaged CUDA transforms
  and the slope pyramid with double-precision NumPy, including periodic borders. Four cases
  from calm to 11 m/s gave maximum absolute errors of 1.11 × 10⁻⁷ in height controls and
  1.02 × 10⁻⁷ in slope moments and 6.89 × 10⁻⁷ in normalized acceleration
  across all four time offsets.
- [WhitecapTest](../tests/WhitecapTest.java) compares 32,768 pairs of
  opposite rays at 435 and 680 nm. At 31 s with a 0.42 rad heading the
  measured open-water fractions at 8.3, 14 and 22 m/s were 0.132%, 1.494%
  and 4.184%. The corresponding mean R₀ values were 0.288, 0.294 and 0.299.
  Reversing direction and rewinding produced identical coverage. An
  overhead roof blocked it at 22 m/s.
- [WaterGeometryTest](../tests/WaterGeometryTest.java) runs once per wave model. It edits the
  water mesh, changes rate, pauses, rewinds, rebases and checks the camera medium inside the
  displacement envelope. At 6 m/s and amplitude 1.35, the Fourier case produced 0.02778 m
  RMS displacement. With the 8 × 8 mesh the green-channel means were 0.897939 on the GPU
  and 0.897651 with Embree.
