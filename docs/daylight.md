# Spectral daylight

The atmosphere integrates the clear sky and the solar beam separately. The sky map illuminated
by that solution drives direct lighting, paths escaping from reflections or refractions, light
subpaths, the visible background and the ray-query API. The RGB renderer uses an integral against
the same observer as the spectral film.

## Coefficients and units

All radial distances in the atmosphere solver are in kilometres. Camera altitude uses one metre
per block, relative to Y = 60. A spherical planet with a 6,360 km radius has a 100 km atmosphere.
The dry air and aerosol scale heights are 8 and 1.2 km. Ozone density rises linearly from zero at
10 km to one at 25 km and returns to zero at 40 km. The integrated thickness is 15 km. See
[Hillaire, 2020](https://diglib.eg.org/server/api/core/bitstreams/f17c98cb-60c8-4a58-b459-181dd009ef4e/content#page=6)
for the reference atmosphere and
[Bruneton's spherical transport model](https://ebruneton.github.io/precomputed_atmospheric_scattering/atmosphere/functions.glsl.html)
for the geometry of solar columns.

- [TSIS-1 HSRS version 2](https://lasp.colorado.edu/lisird/data/tsis1_hsrs/) supplies extraterrestrial
  solar irradiance from 360 to 830 nm. The 0.1 nm resolution product contains one sample per
  0.025 nm. The renderer normalizes the integral against its fitted CIE luminance function to
  14.7 scene units. This matches the scene's lighting scale. Absolute lux would need a separate
  calibration of the camera and the in-game sources.
- Use [Bodhaine et al., equation 30](https://lweb.cfa.harvard.edu/~kchance/EPS238-2014/refdata/bodhaine.pdf#page=6)
  for sea-level Rayleigh optical thickness. Divide by the scale height to recover extinction per km.
  The aerosol model assumes an Ångström exponent of 1.3, single-scattering albedo 0.908, a
  Henyey–Greenstein asymmetry of 0.75 and a game turbidity control on extinction at 550 nm.
- Use [Serdyuchenko and colleagues' measured cross sections](https://zenodo.org/records/5793207)
  at 233 K and a [300 Dobson unit](https://ozonewatch.gsfc.nasa.gov/facts/dobson_SH.html) ozone column.
  Cross sections are averaged into 1 nm bins. The spectrum of the distant Lambertian ground is
  an assumption, with reflectances of 0.10 at 440 nm, 0.14 at 550 nm and 0.12 at 680 nm.

The two measurement tables have their own [attribution and licence](../src/main/resources/assets/spectralgi/daylight.txt)
inside the mod. Normal builds use checked-in data and need no network. The optional commands below
download and verify the pinned sources in a scratch directory.

```powershell
python tools/spectrum/daylight.py D:/sgi-check/daylight --fetch --check
```

## Numerical scheme

[sky_solver.cu](../native/sky_solver.cu) uses discrete ordinates and successive scattering on a
grid in altitude, solar zenith, ray zenith and azimuth from the solar meridian. The angular cells
split at the planet tangent on every shell. Azimuthal symmetry halves storage. Symmetric diagonal
balancing keeps the phase function reciprocal while integrating constant incoming radiance to
itself. A direct solve starts the iteration. Each step convolves over directions, integrates
hemispherical illumination at the ground and transfers the resulting scattering source through
the spherical medium. The ground reflects both the direct beam and the accumulated diffuse field.
The output projection integrates the beam and scattered terms toward the camera. Clipping a cell
against the planet's shadow interval avoids moving the terminator in whole integration steps.

| Setting | Live | Photo and reference |
|---|---:|---:|
| Heights × solar zeniths | 18 × 49 | 36 × 97 |
| Ray zeniths × azimuths | 16 × 12 | 24 × 16 |
| Source steps / view steps | 22 / 44 | 44 / 88 |
| Angular convolution passes | 7 | 12 |
| Diffuse wavelength samples | 15 | 33 |
| Angular projection | 192 × 120 | 512 × 288 |
| Direct optical transfer | 471 | 471 |
| Solar irradiance samples | 18,801 | 18,801 |

Only the angular projection changes when the observer or the sun moves. Turbidity and grid
changes invalidate the scattering field. Under memory pressure the photo solver can reuse
a single three-wavelength workspace and recompute it after a projection change. Set
`SPECTRALGI_STREAM_SKY=1` to force this for comparisons. Both schedules run the same arithmetic.

The solver separates the smoothly varying transport from the solar absorption lines. A cubic
basis reconstructs atmospheric transfer at a requested wavelength, then the renderer applies
the measured incident power at that wavelength. Sampling the ozone cross section at the knots
can alias narrow peaks, so a weighted least-squares projection first fits the basis to all
471 absorption values. Each wavelength triple also transports the negative derivative of
radiance with respect to ozone extinction at the middle wavelength. By differentiating
Beer attenuation this is the radiance-weighted ozone column, including multiple scattering
and paths off the ground. Interpolating that derivative supplies a first-order correction for
the residual absorption between knots. The broadband projection uses the same correction.

The collimated daylight calculation and the light sampler use the same irradiance,
with the finite solar disk resolved by the light sampler. The lunar profile, stellar catalogue and
auroral emission bands supply their own spectra. Legacy discs and procedural
night fill retain RGB models. An HDRI overrides the atmosphere. A `sky` or
`key` expression replaces the corresponding colour. An `illuminant` or `sensor`
expression can operate on the underlying spectrum.

## Sunlight in clouds

The cloud path has three source terms. The beam's first scattering depends on wavelength
and on the angle between the view and the sun or moon. Later orders use broader angular
lobes, and illumination by diffuse sky has its own weight. [The marcher](../native/cloud_path.cuh)
integrates a scalar for each using the same extinction, haze and shadow as the image.
Extinction is grey and the incident spectrum is common to a column. The shader also
supports the original two weights with an analytic first-order lobe for older captures.

Liquid-water profiles use a distribution of radii around 6, 10 or 14 µm, at effective
variance 0.10. Intermediate settings mix the two adjacent profiles at equal extinction.
The profiles describe spherical, nonabsorbing drops illuminated by a uniform 0.27° disc.
The moon uses the same angular smoothing with its own incident spectrum and phase-dependent
flux. This neglects the shape of the illuminated crescent within the scattering kernel.
Liquid profiles do not include ice halos, polarisation or precipitation drops. [Rain](../tools/spectrum/README.md)
has a separate size distribution and angular range. See the [cloud quadrature](../tools/spectrum/README.md#liquid-cloud-droplets)
for grids, references and independent checks.

The solver retains 471 beam transmissions at a representative height 72% of the
way up the layer and unprojected downward irradiance groups. At a path wavelength
the camera multiplies the interpolated phase by this beam transfer and the TSIS
spectrum. For a preview, the sky solver contracts the one-nanometre incident spectrum
with the observer and linear basis functions at each phase knot, then projects these
weights over all angles. A ray evaluates its own angle after filtering the scalar
weights. A corona consequently stays sharp even if it is smaller than a dome texel.
A custom RGB sky sees all terms at map resolution before its output replaces them.

The spectral residual is read from the original sky map. It never has to recover
a dim background by subtracting a bright forward peak. A point inside a cloud
receives only the integrated segment in front of it. Embree uses the same profiles,
columns and angular weights. Outside the deck, only one hemisphere can see it.
The extra first-order weight costs 2.25 MiB live or 16 MiB for a photo at the
standard dome sizes. Spectral paths also retain two more weights for higher
orders and skylight (4.5 and 32 MiB respectively). The cost doubles inside the
layer. Clear skies, custom RGB skies and nights without physical illumination
skip these weight fields.

[CloudSpectrumTest](../tests/CloudSpectrumTest.java) compares the H-alpha sample at
656.46 nm with its neighbours at 655.6 and 657.4 nm. With a dense weather map the
finite segment and open ray gave the following ratios. The last case replaces just
the distant sky with a flat RGB value.

| Eye height | Through the deck | Finite | Open sky |
| ---: | ---: | ---: | ---: |
| 80 | 0.02346 | 0.336521 | 0.336522 |
| 190 | 0.00945 | 0.336519 | 0.336518 |
| 300 | 0.02381 | 0.336511 | 0.336511 |
| 80 with sky replacement | 0.02346 | 0.336521 | 1.000000 |

The lower hemisphere uses a distinct pair of spectral planes for the illumination
of a distant white surface. They share the signed ozone moments and cubic basis of
the directional sky. The shadow texture attenuates only direct illumination. The
ground reflectance multiplies the incident spectrum before projection. A fitted
landscape includes the horizon and cosine-mean transfer in that same spectrum.
`Environment.ground(red, green, blue)` sets a linear albedo. When all three values
are zero, the renderer extends a darkened horizontal field below the horizon.

For a second check, fix the view, extinction and wavelength. A cloud lit by a
collimated source has an angular response A + B p(r) as the radius r changes.
The difference ratio (L₁₀ − L₆)/(L₁₄ − L₆) removes A and B. The test recovers
the phase signature at 450, 550 and 665 nm using a half-width black plate.
The opposite side of the image looks out into the dome. The largest absolute
error against the rounded reference ratios was 0.00052 on both the solar and
full-moon coronas, at four angles from 0.5 to 3°. Six directions at 135–178°
across the cloudbow and glory gave an error of 0.00126 in sunlight.

### Ice clouds

Use `Environment.cloudIce(.5f)` or `--cloud-ice 0.5` with volumetric
clouds enabled. The layer uses the same density, wind, shadows, daylight
and sky residual, with ice in place of liquid. The parameter is the
fraction of extinction assigned to smooth prisms. Zero selects rough ice,
one selects smooth ice. The in-game **Smooth ice** control can also
switch off, restoring liquid. This is a single cloud deck. Its ice phase
is an artistic choice independent of snow on the ground.

The [generator](../tools/spectrum/README.md#ice-crystals) traces reflection
and refraction by randomly oriented finite prisms. The caustic through two
side faces lies around 22° from the sun or moon. Entering a side face and
leaving through the base, or the reverse, contributes the wider feature
around 46°. For a prism angle A, the ideal minimum deviation at index n is

```text
d_min = 2 asin(n sin(A/2)) − A
```

A finite source and a distribution of incidence angles put the peak
slightly outside the minimum. Blue light bends farther, leaving red on the
inside. The 1,185 angular knots now concentrate on those two minima when
this profile is active. The detector sees the phase at the path wavelength.
A ray that ends on a mountain uses only the intervening cloud. Illumination
can also reach the scene through reflections and diffuse transport.

The model treats the rough component with rotational blur. It does not
trace oriented plate or column populations, polarisation, a separate
cirrus deck or the detailed shape of the lunar crescent. The radius for
liquid droplets does not set the size of the prisms.

### Motion and cloud growth

With **Cloud growth** enabled, the turbulent field rises through the
layer while the slower chart changes moisture, tower height and liquid
content. A fixed wind transports them horizontally. `WindTrack` integrates
the velocity vector when the heading or speed changes. The offset uses
two floats per axis and is reduced modulo the cloud period in double
precision. The same movement drives camera rays, direct shadows and
the three-dimensional shading inside the deck.

We use the 0.78 m/s median mean cloud-base updraft from
[Lareau et al. (2018)](https://journals.ametsoc.org/view/journals/atsc/75/7/jas-d-17-0244.1.xml)
as a scale for fair-weather motion. One vertical crossing spans 0.111
periods of turbulence. Three periods pass in a single chart cycle.
Rounding to whole cycles per day gives a seamless wrap of the simulation
clock, including the chart. [The clock test](../tests/native/convection.cpp)
finds effective speeds from 0.710 to 0.851 m/s across the supported
integer thicknesses. Storms stretch the vertical scale along with the
layer. The real-time approximation samples the phase at 12 Hz. Reference
and photo use the captured time directly.

This is a procedural model. It has no thermodynamic water budget or
dynamic coupling between collisions and condensation. A custom `cloud`
stage can paint over the chart. The billows still rise within it. Disable
growth for frozen shapes or to move only the pattern supplied by a pack.
Existing captures retain their setting. Use `--convection on` or
`--convection off` to override it in the headless renderer.

### Shadows inside the cloud

The [transmission table](../native/atmosphere.cuh) stores sixteen
slices of the same advected volume used by the camera march. Each
texel follows the key direction from the base to the top. A camera
sample projects back to that base and uses the two slices surrounding
its altitude. The reference is the base along the ray. A vertical
projection at the sample's horizontal position would put the shadow
on a different bank at sunset. Outside the deck a receiver below the
base reads a single filtered transmission.

The live table uses 512 × 512 columns with three quadrature points per
slice and the full table uses 1024 × 1024 with eight. They cost 16 and
64 MiB respectively. Wind displacement, a camera move or an unrelated
animated sky program can move the lookup without reintegrating the
table. Changing the weather map, illumination angle, layer shape or
wind shear requires a new table.

Interpolate along a column in optical depth. Let h be fractional height
in a slice, D the total optical thickness of the slice, d its slant length
and U and L the mean extinction coefficients above and below the sample
within the slice. The remaining thickness is

```
(1 − h) [D + h d (U − L)].
```

The live view omits the second term. Photo and reference modes use
midpoint estimates for U and L. This integrates affine extinction exactly
given exact endpoints. The [interpolator](../native/cloud_shadow.cuh)
bounds the result by the neighbouring depths and shares their limits
across a slice boundary. The approximation still smooths small structures
inside each shadow texel. Grazing beams without a usable upward projection
retain a bounded secondary march. The [native test](../tests/native/cloud_shadow.cpp)
covers world and eye coordinates, wraparound, continuous limits and
nonnegative linear extinction.

## Narrow fields of view

The weather bake always covers the sphere. A 12° vertical field of view
only spans 51 rows of that map in real time and 137 in a photograph.
A long lens can therefore reveal the interpolation grid, particularly
in front of the Sun. For narrow views a second, perspective chart resolves
clouds and programmable skies inside the camera's field of view. This is
an angular refinement. The ray still integrates the same three-dimensional
density function. The sky, reflected rays, stars, spectral transport and
full-resolution reconstruction read the same chart wherever it is present.

The frame occupies the central 80% of each dimension. The outer 5% on each
side blends back to the sphere. This blend is baked into radiance, cloud
weights, air transmission, bow amplitude and sky emission. It costs no
second lookup at a chart boundary. The key and lightning integral remain
at fixed addresses. The CPU copy includes the extra texels even when a
scene wholly below the deck can skip the 3D density texture.

At 16:9, the live chart is at most 896 × 504 and the photographic chart at
most 2304 × 1296. RGB and transmission in a four-float record cost 6.9
and 45.6 MiB respectively at these limits. Extra scalar fields depend on
the active effects. The [allocation policy](../native/atmosphere/focus.h)
requires a material gain over the spherical grid. Small images and skewed
camera frames keep the spherical path. Supplying `SPECTRALGI_SKY_PATCH=0`
before starting the renderer disables the chart for diagnostics. Checkpoints
record this choice.

[SkyPatchTest](../tests/SkyPatchTest.java) uses the programmable sky to
draw a sinusoid above the angular Nyquist limit of both base grids. At
192 × 120, correlations to the expected pattern exceeded 0.996 across
pans, a lens change, a return from wide angle and the CPU and GPU films.
The [addressing test](../tests/native/sky_patch.cpp) covers poles, the
longitude seam, chart corners and compact fields for either hemisphere.

## Air between the eye and a surface

The sky projection has a lower hemisphere. A descending ray can miss the planet, or reach a
ground boundary through a finite column of atmosphere. The solver stores separate direct and
diffuse ground terms, with extinction back to the observer. Only the first sees the solar cloud
shadow at the intersection. The estimated surface colour modulates these terms. Beyond the
available Minecraft landscape we blend into the horizon radiance and the cosine mean of the
sky. This fallback lights escaping rays. It supplies no intersection for an object, shadow
or extension ray query.

A hit on the scene uses a different measurement. With **Aerial perspective** enabled,
the renderer evaluates `L_air + T_air × L_surface` from the camera to the first hit. It
projects the atmosphere's multiple scattering field onto the current sun direction and
keeps height, view zenith and relative azimuth. For each cell, Simpson integration gives
three density columns along the curved planet. The source at the midpoint uses the exact
sun phase angle, a shadow from the cloud field and the interpolated multiple scattering
source. It is integrated with the cell's exponential attenuation. The photo estimator
samples the optical coefficients and extraterrestrial irradiance at its packet wavelengths.
A reverse connection to the camera receives only transmission. Adding the source to every
light connection would count it many times. [Custom integrators](ray-queries.md) receive
both terms separately.

The source interpolation holds the solar zenith at the camera when sampling the diffuse field.
The clear-air calculation covers the primary segment. It approximates roof shelter with a
height column, the local clear-air fraction of a cloud crossing with the mean of the front
and back transmittances, and live RGB with a single cell and preintegrated colour. Photo
segments have up to 64 cells. Escaping rays already receive the sky solution. Underwater
views, homogeneous haze, sun-only scenes, HDR environments and overrides of `sky`, `key` or
`illuminant` have their own transport. Aerial perspective is enabled for new game views with
a sky. Captures made without the feature keep their previous behaviour.

## Finite landscape

The one-block horizon mesh can preserve a separate canopy or thin roof
over the surface. It looks through up to one section of solid cover and
requires two cells of air. At larger distances a single-surface proxy
keeps known terrain under a non-foliage deck with at least 16 blocks of
clearance. Thick roofs and multiple overlapping spans can still simplify
into a single surface. Use exact geometry for a hero structure.

A photo can contain less terrain than the client had available. The saved [extent](../src/main/java/dev/spectralgi/LandscapeExtent.java)
uses occupied chunks from the actual result, accounting for partially filled groups. Each
angular sample is constrained by all missing chunks whose angular spans touch either adjacent
interval. This lets the GPU interpolate 24 distances without looking through a narrow gap.
The final 18% of each horizontal range fades to the sky. Altitude alone causes no fade.
Geometry remains present for shadows and reflections. Details of the outer boundary can
therefore remain visible in a reflection. The effect is a camera convention for streamed
terrain. It is independent of the atmospheric density and the daylight display curve.

The camera response in this band is `(1-f) × (L_weather + L_air + T × L_s) + f × L_sky`.
The spectral sky contribution includes the visible solar disc. Only `(1-f) × T` multiplies
a reverse connection. Headless RGB and live spectrum apply the transition at resolve.
A camera facing a black wall at 455 m with a 500 m limit gives half of the background.
The 0.025 nm spectral integral was (0.337776, 0.455176, 0.479846). The largest channel
difference from the GPU path tracer, Embree and the two live paths was 0.191%.

## Starlight

**Weather and water → Sky and weather → HYG catalogue** turns on a rotating
night sky. SpectralGI packages 8,920 records from the [HYG 4.1 catalogue](https://github.com/astronexus/HYG-Database/blob/c7f7f883fe678cc7680169a50ccd7dcc49b060ce/hyg/README.md)
down to apparent visual magnitude 6.5. See the [data notice](../src/main/resources/assets/spectralgi/stars.txt)
for attribution, changes and the CC BY-SA 4.0 licence of this asset. Run
`python tools/spectrum/stars.py <directory-with-hygdata_v41.csv> --check`
to reproduce the binary from the pinned catalogue. There is no network request in game.

* J2000 right ascension and declination set the relative positions. Zero
  hours follows the game's sun, with north set by the tilt of its orbit.
  Turning the camera leaves the constellation fixed in world space.
  The game provides no terrestrial calendar, latitude or precession.
* The [magnitude scale](https://www.phys.k-state.edu/personal/wysin/astro/magnitudes.html)
  sets relative visual flux proportional to `10^(-0.4 m)`. The zero point of
  1.1 × 10⁻⁶ in scene units, twilight fade, broadband extinction near the
  horizon and exposure are rendering choices. The star colour uses
  [Ballesteros (2012), equation 14](https://arxiv.org/pdf/1201.1809#page=4)
  to convert B−V to an approximate temperature, limited to 1,800–40,000 K.
  Each packet evaluates a Planck spectrum normalized to this visual flux.
  This approximation omits absorption lines and variability.
* Outside a custom `sky` replacement, evaluate the catalogue at the ray
  direction after looking up the smooth dome. Each source has a truncated,
  normalized Gaussian profile in chord distance with σ = 0.00057 radians.
  In a live camera pixel, widen this by the variance of a box of equal
  solid angle, up to σ = 0.0016. Use the unbroadened profile for reflection
  and photo samples. Both paths include cloud transmission. Cell lists
  wrap at the meridian and include overlaps at the poles.

[StellarTest](../tests/StellarTest.java) measures the spectrum of Arcturus
and Spica, inserts an opaque cloud field and integrates a pencil beam.
For the green channel the independent wavelength integral was 0.537151.
RGB, live wavelengths, GPU photo and CPU photo gave 0.537023, 0.537023,
0.537035 and 0.537031 in a test with clear air. The
[native test](../tests/native/stars.cpp) checks cell coverage at the centre
and edge of every source and integrates isolated profiles at four pixel sizes.

### Unresolved light and the moonless sky

A numerical table derived from [NASA SVS Deep Star Maps 2020](https://science.nasa.gov/svs/deep-star-maps-2020/)
supplies the relative distribution of faint stars, including the dark
lanes of the Milky Way. [The converter](../tools/spectrum/galaxy.py)
uses a trimmed mean followed by a robust estimate of the surrounding
light at about one degree. This attenuates stellar cores and extended
bright wings. The input is a visualization with clipped peaks and
adjusted colour. It cannot give precise fluxes for individual stars.

One S10 is the brightness of a tenth-magnitude star per square degree.
The [La Palma summary, section 1.3](https://www.ing.iac.es/Astronomy/observing/conditions/skybr/skybr.html)
gives an approximate all-sky mean of 100 S10 for starlight. At unit
Starlight, the direct catalogue accounts for 23.41 S10 in photopic Y.
The remaining 76.60 S10 is the mean of the diffuse grid, weighted by
solid angle. This budget precedes atmospheric transmission. Both
components turn together and fade under cloud and near the horizon.

The dark-sky background includes a thin emitting shell 90 km up and
zodiacal light. The shell has a zenith strength of 205 S10. The dust
model uses the game's solar plane for ecliptic latitude and the
approximation in [Table 2](https://www.ing.iac.es/Astronomy/observing/conditions/skybr/skybr.html).
The zenith brightness away from the Milky Way is of the order of
[Paranal's measured dark-time V band](https://eso.org/sci/facilities/paranal/astroclimate/Obsconditions/NSB.html).
This comparison uses the mod's magnitude scale. Colours of the residual
field use RGB spectral reconstruction. The model does not resolve
individual airglow lines, solar cycles, clouds of interplanetary dust
or local skyglow from towns. A pack can add line emission with
[`airglow` and `sky_bands`](extensions.md).

Enabling either HYG or lunar phases selects the revised night background.
The diffuse stellar field follows the HYG switch and Starlight control.
Snapshots with neither feature use the previous night background. At zero
starlight the backgrounds still differ. Changing the catalogue or lunar
mode therefore invalidates the night map and live reconstruction history.

## Lunar phases

**Sky and weather → Lunar phases** follows the world's eight nights. The
Sun and Moon occupy opposite directions in the game. A phase selects the
illuminated part of the Moon as seen from the world. It does not change
its orbit. A full moon is phase 0, the last quarter is 2, a new moon is 4
and the first quarter is 6. A new moon obscures stars without emitting a
direct beam. Leave the option off for a uniform legacy disc. Older scene
files keep that behaviour.

### Angular size and exposure

The game defaults to 3.2° in a fresh configuration. At 1920 × 1080 with
70° vertical field of view the centred disc spans 43.08 px (1457.82 px²,
0.0703% of the frame). In a view through the garden gate this leaves
space between the moon and the lintel. Select 5.72° for a 77.06 px disc
(4663.29 px²), close to the width of the vanilla full moon. We measured
a 78 × 78 px square core on the centred vanilla sprite above one quarter
of its peak contrast against the sky.
An explicit setting or saved camera wins. A missing diameter in an old
record keeps the original 0.5200997° cone. Game settings, the film script,
`--moon-diameter` and `Environment.moonDiameter` accept 0.1° to 6.5°.

Select 0.52° to approximate the
[half-degree diameter seen from Earth](https://science.nasa.gov/mission/hubble/multimedia/hubble-glossary/).
A uniform angular cone with
diameter d in radians covers 4π sin²(d/4) steradians. At 0.52° this is
6.4692 × 10⁻⁵ sr, or 0.2124 square degrees, about 0.00103% of the
hemisphere. The contrast with
the horizon can make the Moon [look larger](https://science.nasa.gov/solar-system/moon/the-moon-illusion-why-does-the-moon-look-so-big-sometimes/).
The renderer keeps the same angle at every altitude.

For a centred disc on a perspective camera with H rows and vertical field
of view F, the diameter in pixels is H tan(d/2) / tan(F/2). At 1920 × 1080
and 70° the 0.52° option gives 7.00 px (38.48 square pixels, 0.00186% of this frame).
At 1.25° it is 16.83 px (222.35 square pixels). At 3840 × 2160 the
diameters double and the areas quadruple. The angle and solid angle
stay fixed. The setting tooltip reports the centred projection at
the most recent game field of view and current display height.

These figures describe the geometric footprint before sampling, lens
blur and bloom. Perspective stretches off-axis discs. For a separation
a from the optical axis, the entire ellipse occupies the centred area
times (1 − sin²(a) / cos²(d/2))⁻³ᐟ², provided the cone is in front of
the camera. The [AngularDisc API](../src/main/java/dev/spectralgi/api/AngularDisc.java)
returns this full area, including any part outside the frame.

The light look uses a shorter exposure on a directly visible lunar disc
and an intermediate one for bloom. Its clear-sky reference follows the
illuminated fraction, angle and altitude. Long lenses reveal the terrain.
Small discs remain bright in wide shots. The exposure target follows the
diameter as a fraction of frame height. Its midpoint is about 1.76% of
that height (19 lines at 1080p, 38 at 4K). At about 4% the display
keeps enough headroom for the contrast between the maria and the
highlands. The reflected highlight retains a separate, wider transition.
Changing the output size alone
leaves the target unchanged. The projection uses the current view
and honours the recorded diameter. The film pipeline allows for the
lens aperture and reconstruction filter. A custom Sky stage affects the
background independently. A new moon, uniform profile, underwater camera,
zero highlight roll-off or custom Key, Illuminant, Sensor or Post stage
bypasses the local exposure adjustment.
Exposure votes, reflections and linear EXRs are unchanged. For scientific
work use the linear film. A bare RGB image without the surface guides
has no way to distinguish a bright foreground source crossing the disc.

### Lunar radiance

* [LunarData.java](../tools/spectrum/LunarData.java) uses the LROC colour
  mosaic and LOLA elevation grid from [NASA's CGI Moon Kit](https://science.nasa.gov/svs/cgi-moon-kit/).
  Height contours are swept from the observer and the Sun independently.
  Only the visible fractions common to both are lit. The two projected
  lengths of a facet give the ratio cos(i) / (cos(i) + cos(e)) in the
  [Lommel–Seeliger law, equation 6](https://ntrs.nasa.gov/api/citations/20160003585/downloads/20160003585.pdf?attachment=true#page=16).
  The downloaded image supplies relative detail. Its colours have been
  processed, so this conversion does not establish an absolute albedo.
  The build includes a fixed near-side view. It omits libration, finite
  solar penumbrae on the surface, Earthshine and opposition surge.
* The seven illuminated profiles use 512 × 512 samples and a square-root
  encoding. Each has unit mean over the angular disc after bilinear
  interpolation. The normalization includes the fractional footprint of
  each basis function at the limb. The proposal remains uniform over the
  complete disc, including its shadowed part. Direct lighting, visible hits
  and connections use the same spatial radiance. At equal beam settings a
  crescent redistributes the flux. Minecraft's moon size controls its
  **total** strength through the existing game brightness curve.
* The wavelength dependence follows the seven entries of
  [Cramer et al. (2013), Table 1](https://nvlpubs.nist.gov/nistpubs/jres/118/jres.118.020.pdf#page=4).
  Divide these measured irradiances by the solar reference through a
  3 nm band and interpolate the ratios. Extend the end slopes to the
  spectral limits. A factor of 1,000 raises the signal for night play.
  The measurement is of one lunar geometry. The phase-dependent strength,
  absolute exposure and dark-sky floor are artistic choices. The narrow
  absorption lines come from TSIS-1. See the [data credits](../src/main/resources/assets/spectralgi/lunar.txt)
  and [regeneration instructions](../tools/spectrum/README.md#lunar-surface-and-broadband-response).

On phase-aware nights the sky solver evaluates its existing source
field at the Moon's elevation and mirrors the relative azimuth. This
works because the two emitters are antipodal. During twilight, each
wavelength group adds the two source projections with the solar fade
applied only to the Sun. The source volume and angular quadrature are
shared. Deep night takes one projection. The cumulative ozone moment
is weighted with the middle wavelength of each group. The collimated
terms use 1 nm optical data and their own phase functions.

Aerial perspective and the cloud layer receive this spectrum too. A
finite air segment has independent visibility and slant columns for
both emitters. In the cloud model one collimated direction is active
at a time, with the twilight sky supplying diffuse illumination.
Legacy captures continue to use the older RGB night fill.

[MoonAirTest](../tests/MoonAirTest.java) compares the difference between
a full moon and a new moon with a daytime source at the same elevation.
At seven wavelengths the largest relative difference from the expected
ratio was 0.22% across four sky directions and 0.095% along a 260-block
camera segment. A thick layer transmitting 2.19% preserved the H-alpha
depression. Its line-to-continuum ratio was 0.3365 on both the finite
segment and the dome. [The angular test](../tests/native/air_transport.cpp)
compares the combined source with two independent projections at several
elevations including twilight.

[The native integral](../tests/native/lunar.cpp) tests angular energy,
orientation and terrain shadows at 1,577 samples across the diameter.
[LunarTest](../tests/LunarTest.java) checks a narrow pencil of light,
both sides of the terminator, a dark new moon and a diffuse receiver.
For one quarter-moon ray the 0.1 nm integral in green was 365.655.
Live RGB, live wavelength packets, GPU and CPU photos measured
365.643, 365.643, 365.656 and 365.623.

## Independent checks

The random walk in [sky_walk.cpp](../tests/reference/sky_walk.cpp) includes no renderer headers.
It uses double precision, delta tracking, absorption survival weights, explicit sunlight at
scattering events, diffuse ground bounces and Russian roulette. Transmittance to the sun uses
Gauss–Legendre quadrature split at the tangent and at every ozone profile boundary. The
companion script prepares coefficients from the raw measurements. Use a C++17 compiler with
thread support. The arguments give paths per wavelength per case, workers and seed. Use UTF-8
for the CSV and log redirections.

```powershell
$root = (Get-Location).Path
$out = "D:/sgi-check/daylight"
python tests/reference/solar_bands.py $out "$out/bands.txt"
g++ -O3 -std=c++17 -pthread tests/reference/sky_walk.cpp -o "$out/sky_walk.exe"
Push-Location $out
try {
    & ./sky_walk.exe 4194304 9 68061 bands.txt | Out-File -Encoding utf8 reference.csv
    java --enable-native-access=ALL-UNNAMED -cp "$root/build/libs/spectralgi-0.6.0.jar" '-Dprobes=true' "$root/tests/SolarSpectrumTest.java" | Out-File -Encoding utf8 probes.log
    python "$root/tests/reference/compare_sky.py" reference.csv probes.log
    python "$root/tests/reference/solar_rgb.py" $out white.txt
    & ./sky_walk.exe 1048576 12 172937 white.txt 0 | Out-File -Encoding utf8 zenith.csv
    python "$root/tests/reference/solar_rgb.py" $out white.txt --estimates zenith.csv
} finally {
    Pop-Location
}
```

For the seven bands at 400, 450, 515, 550, 602, 656.46 and 710 nm, six daylight conditions
supply 42 observations. Three additional evening cases in the reference exclude the game's
night emission floor. They are kept separate. The 264,241,152-path run gave the following
selected measurements on an RTX 5060 Laptop GPU compared with the CPU reference.

| Quantity | Before ozone derivative | With derivative |
|---|---:|---:|
| Relative difference at 602 nm, sun Y 0.15, view Y 0.03 | +1.320% | −0.053% |
| Largest absolute relative difference among 42 daylight probes | 1.320% | 0.422% |

The reference standard error for the 602 nm observation was 0.035%. The largest remaining
difference was at 710 nm and an altitude of 2.74 km, with a reference standard error of
0.301%. These checks evaluate the chosen atmosphere against an independent solution of
that model. They cannot establish agreement with a photograph.

The first pair above predates the [1 nm standard observer](colour.md).
With the CIE table the 602 nm difference was −0.052% and the maximum
among all 42 probes was 0.476% at the same 710 nm case. In the additional
broadband test, [solar_rgb.py](../tests/reference/solar_rgb.py) integrates
the published solar samples and sensor response on the 0.025 nm grid.
Direct transmission uses an independent 131,072-interval spherical
density quadrature. Diffuse transmission uses the zenith result for
case 0 from 470 unit-irradiance bands with 1,048,576 paths each.
Only the transfer function is binned. Each bin's power still integrates
the original solar lines. The last column covers Monte Carlo uncertainty
of the reference, excluding wavelength discretization.

| Linear channel | Direct reference | Direct GPU | Zenith reference | Zenith GPU | Zenith reference SE |
| --- | ---: | ---: | ---: | ---: | ---: |
| R | 10.940978 | 10.941011 | 0.053566 | 0.053548 | 0.000042 |
| G | 11.677150 | 11.677636 | 0.126507 | 0.126648 | 0.000045 |
| B | 9.473088 | 9.474349 | 0.290314 | 0.290609 | 0.000079 |

The largest relative differences were 0.0134% for direct and 0.112% for
diffuse. The test limits remain 0.1% and 0.4% respectively.

The two-sided finite-difference test in [air_transport.cpp](../tests/native/air_transport.cpp)
checks five derivatives against fresh solves. The largest relative difference was 0.088%.
The H-alpha light-to-continuum ratios in [SolarSpectrumTest](../tests/SolarSpectrumTest.java)
were 0.3365 for the disk and 0.3371 at the zenith. The previous RGB upsampling path returned
0.9999 and 1.0002. The independent sky light samples agreed with 4,073 solar and 1,574 sky
camera rays to within 0.00043% at the paired endpoints.

[AerialTest](../tests/AerialTest.java) compares transmission against independent density
integration at 32, 480 and 1,200 metres. Maximum absolute error was 1.45 × 10⁻⁷. A roof
also removed the source on the covered segment. For a black wall at 480 m, integration at
0.025 nm intervals gave linear RGB (0.00360476, 0.00791310, 0.01682654). The largest channel
differences were 0.015% for GPU path tracing, 0.048% for Embree, 0.024% for live spectrum,
0.622% for live RGB and 0.118% across the remaining photo estimators. This experiment
checks wavelength integration and ownership of the camera term within the chosen atmosphere.
These 480 m values predate the 1 nm observer.

With the updated detector, the 480 m integral is (0.00355286, 0.00795111, 0.01681826).
For a separate branch test, put the front of a glass block 32 m from the camera with
black walls trapping both exits. The RGB integral of that first air segment is
(0.000237448, 0.000532166, 0.001130677). The old interactive path used the traveled
distance to recognize the camera segment. Loading a deferred ray reset this distance,
adding another finite light source. The red component reached 0.00094956 even with
dispersion disabled. Now only the initial unsplit camera event can add that term.
`AerialTest -Dsplit=true` runs 128 samples on each of 48 × 32 pixels. With the default
split setting the maximum relative errors were 0.014% without dispersion and 0.028%
with dispersion.

## Rain and snow in one frame

The client asks loaded biome data which form of precipitation can fall at each of
16 × 16 × 16 fixed sample centres. Samples are four blocks apart in X, Y and Z.
The lattice moves eight blocks at a time, reusing 3584 samples for a step along
one axis. A refresh after 40 game ticks picks up biome edits and newly loaded
chunks. Missing chunks temporarily inherit the eye's phase. A uniform region uses
the compact, single-phase camera record. There is no biome scan in dry weather
once both moist surfaces and the thin snow layer have dried.

Rain and snow keep separate fall speeds, wind response and projected footprints.
Trilinear interpolation of three indicator functions gives a partition of unity.
Each drop or flake scales its optical depth by its local weight. At the snow line
both populations can be visible. The same liquid fraction weights surface
wetting, window beads and small impact waves. The air above the canopy and a
sheltered block below still differ through the existing exposure tests. The
solid fraction feeds the [surface snow](#surface-snow) response. The game
still places and removes its own snow blocks.

This map resolves nearby weather. The particle radius is 20 blocks and each
axis of the map spans 60 blocks between the first and last samples. Farther
out the closest face extends outward, so the wet boundary on distant terrain
can change as the window moves. One storm clock supplies surface moisture and
decay throughout the map. It does not track the rain history of each block.
The dome, fog and rainbow remain regional or camera-local effects. See the
[field API](extensions.md) for setting an explicit snow line.

## Surface snow

**Terrain & light → Surface snow** controls a fine optical coating. It
follows the snow fraction of the same precipitation field, independently
of the streak and wet-surface switches. In uniform weather the camera's
biome selects the phase. Upward-facing opaque surfaces and the upper
spray of a foliage block can catch snow. The height survey resolves
shelter to a block column. The surface can remain pale after particles
disappear. The control never
changes blocks, collision or the block outline.

The clock in [SnowHistory](../src/main/java/dev/spectralgi/SnowHistory.java)
integrates snow water equivalent and excess ice surface area above a
440 µm reference grain. Fresh snowfall enters at 80 µm. Ageing relaxes
the excess area over 130 game seconds. Mass approaches 1.45 mm times the
storm gradient over 42 seconds during precipitation and decays over 170
seconds after it clears. These are visual time scales. A world loaded in
a storm starts with 100 seconds of prior exposure. The camera carries a
regional history, so a newly seen patch inherits the storm's age. There is
no per-block thermodynamic simulation.

Wind redistributes up to 32% of the available powder across immediate
neighbours in a single step. A rise blocks outgoing flux. Powder that
leaves a ledge falls out of this model. At a high overhang the renderer
filters deposits over less than half a block on either side of the
edge. The width varies with wind and local texture. An opening must be
at the height of the receiver. Lower ledges, short steps and shaded
foliage cannot supply this fringe. Columns give no information about
a vertical wall between two adjacent samples.

Three world-space noise bands vary thickness. A fourth at a different
orientation adds fine relief. Their analytic gradients perturb the
normal. A leaf catches clumps according to its inclination. The
[optics](materials.md#powder-on-a-substrate) use the resulting local mass.
Use the [snow stage](extensions.md#weather-stages) for swept paths or
a per-material override.

## Drainage on wet blocks

The [rain film](../native/rain_storage.cuh) starts with a unit of water
on the highest exposed solid in each column. The terrain map already
used for shelter and shoreline waves supplies the heights. Each of
three simultaneous steps exchanges one eighth of the difference in
storage between level neighbours. At a lip, three sixteenths of the
higher store leaves along that edge. A step down of up to 1.125 blocks
receives it. A taller drop or an open pond drains the film. Unknown
columns and the edge of the map have zero flux.

A three-block halo lets each CUDA block compute its tile in shared
memory. One byte per column persists until the terrain map changes.
Each stored unit is 1/64 of the original film, with a ceiling just below
four films. CPU workers use the same map. If the environment module
is absent the host computes the response with a full-grid stencil.

[Shading](../native/wet.cuh) interpolates storage only among columns at
the receiver height. The storm clock, local liquid fraction, surface
slope and pores determine how much reflects as a water film. This keeps
a wet rim and stronger reflections in the lower paving. Shelter, snow
and dry air still suppress fresh liquid at the receiving point.

The map describes a uniform shower over the local terrain. Rain history
is shared across the scene. Partial blocks are sampled at the column
centre, and the model has no gutters under roofs or secondary drips
from tall ledges. It changes shading without placing water blocks.
