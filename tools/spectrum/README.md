# Spectral sampling and rain optics

These tools are for changing the underlying model. The ordinary mod build uses the checked-in tables.
`fit.py` fits the positive, balanced wavelength packets used in the camera and light walks. The
[transport experiments](../../docs/transport-validation.md) include the film tests for those packets.

## Importing a measured spectrum

[`curves.py`](curves.py) converts a local two-column CSV or one of 41 standard
CIE lamp columns to a portable `.sgi` program. The [spectral data guide](../../docs/colour.md#measured-light-and-paint)
lists the commands, attribution, normalisation and independent integration check.

## Optical model for liquid rain

The camera and light paths see a wavelength-dependent addition to the existing atmospheric sky.
[Sun Shower](../../examples/sun-shower/SunShower.java) is a small example of how to light a local
shower while retaining gaps in the clouds. The sky stage, the environmental importance distribution,
the CPU worker and the interactive display all see the same angular feature.

1. [Daimon and Masumura](https://refractiveindex.info/?shelf=main&book=H2O&page=Daimon-20.0C)
   give the refractive index of liquid water at 20 °C. The four-term fit in
   [mie.h](mie.h) uses the vacuum wavelength in micrometres. The runtime interface uses nanometres.
2. For a transparent sphere of diameter D, set x = πD/λ. Use a downward recurrence for the internal
   logarithmic derivative and an upward recurrence for the two external Riccati–Bessel solutions.
   The [partial-wave formulas](https://miepython.readthedocs.io/en/3.2.0/07_algorithm.html) give
   the electric and magnetic scattering coefficients. The squared magnitudes of the two far-field
   amplitudes sum to 2π x² times the differential scattering cross section per unit projected area.
   This is an unpolarized solution. Its integral over the sphere equals the scattering efficiency.
   Keeping this normalization matters because the unresolved drop model already supplies projected area.
3. Integrate the cross section over the Marshall–Palmer distribution in [rainfall.h](../../native/rainfall.h).
   Each diameter bin is weighted by its exact projected area. The boundary at 1.8 mm is shared with
   the resolved streaks. Convolve the resulting field over the solid angle of the sun using spherical
   ring intersections and the same disc radius as [dome.cuh](../../native/dome.cuh). The angular grid
   is measured from the point opposite the sun. Primary and secondary bows, the reversal of the colour
   order and the lower intensity between them follow from this calculation.
4. [encode_rain.py](encode_rain.py) factors the square root of the phase table by SVD, then quantizes
   each factor separately. [phase_profiles.h](../../native/phase_profiles.h) reconstructs the nonnegative
   field once on the host. The GPU receives the expanded profiles on demand. The secondary RGB table
   integrates the interpolated profile against the renderer's own CIE matching functions under a flat
   illuminant. A dry scene does not allocate the scattering tables on the GPU.
5. [rain_light.cuh](../../native/rain_light.cuh) integrates the attenuated solar beam to each drop and
   the attenuated return to the viewer. Where a cloud field is active, it samples the same projected
   cloud transmission used for direct lighting. Finite camera segments test the scene's rain shelter
   grid. The camera receives the pre-integrated foreground once, following the same convention as
   lightning and cloud radiance. Escaping paths instead see the environment, including through glass
   or in a reflection. The dome stores the rain column weight alongside each RGB value. The spectral
   estimator removes the pre-integrated component and evaluates the phase at each sampled wavelength
   before applying the illuminant and detector programs. An explicit RGB sky override replaces this
   decomposition.

## Rebuilding

Compile the independent C++17 generator with optimization. The numerical export is little-endian
float64 in wavelength, rainfall profile, angular sample order. Run the following from the repository
root on x86-64, with NumPy installed for the final step.

```powershell
g++ -std=c++17 -O3 -march=native -ffp-contract=fast -fno-math-errno tools/spectrum/rain.cpp -o rain.exe
./rain.exe rain.f64 8 1024 360 5 95
python tools/spectrum/encode_rain.py rain.f64
python tools/qa/validate.py native --only mie --only rainbow
python tools/build.py
python tools/qa/validate.py gpu --only RainbowTest
```

The arguments after the output file select threads, diameter bins, starting wavelength, spacing and
count. Increasing the count to 189 and decreasing the spacing to 2.5 nm evaluates the intermediate
wavelengths as a separate error check. Rounding in the binary export and the quantized factorization
can vary with the compiler, CPU and linear algebra library. Keep the executable and intermediate data
outside version control.

## Limits

This is a single-scattering approximation for the backscattering region of a locally homogeneous
rain column. The rest of the weather model supplies the broad background. The profile tapers near
12 and 76 degrees. The narrow forward diffraction peak does not enter the angular table. The column
ends at the first visible surface or the cloud base, with a maximum integration length of 1.8 km.
A direction below the horizon with no terrain hit uses a sea-level continuation. Only the finite
camera segment checks local roofs. The distant light field has no per-object shadow map for the rain.

The atmospheric sky and the finite foreground remain RGB approximations outside the explicit
dispersion term. Multiple scattering in the rain shaft, polarization memory, deformed millimetre
drops and twinned rainbows are outside this model. See the nonspherical results in
[Sadeghi et al.](https://sadeghi.com/Sadeghi-2012-Physically-Based-Simulation-of-Rainbows.pdf#page=10)
for the effect of large-drop shape. The two rain layers use physical size and cross-section units,
but rainfall rate is inferred from the game's weather gradient.

## Liquid cloud droplets

[cloud.cpp](cloud.cpp) integrates Lorenz–Mie differential scattering with the
same [water index and sphere evaluator](mie.h) as the rain table above.
Use the modified gamma number distribution in
[Pörtge et al., Eq. 4](https://amt.copernicus.org/articles/16/645/2023/amt-16-645-2023.html)
with effective variance v = 0.1. Multiplication by projected area gives the weight
r^(1/v − 1) exp(−r / (v r_eff)) dr. Divide by the correspondingly weighted scattering
efficiency. The resulting phase is per steradian. The radii 6, 10 and 14 µm are
art controls for liquid clouds. There is no inference of a droplet spectrum from
the humidity of a Minecraft biome.

For an amplitude expansion of order n the angular intensity is a polynomial of degree
at most 2n in the cosine. Integrating its Legendre moments through 2n takes a Gauss
rule of order at least 2n+1. The generator accumulates a small set of rounded rule
sizes and convolves the combined moments with a uniform solar cap of area
2π × 1.105 × 10⁻⁵ sr. It checks the integral against the sphere cross section at
each wavelength. Midpoints in u run from 0 to 1 with r = u(23 + 33u⁹) µm.
A final argument of 1 uses uniform radii up to the same 56 µm cutoff.

```powershell
g++ -std=c++17 -O3 -march=native -ffp-contract=fast -fno-math-errno tools/spectrum/cloud.cpp -o cloud.exe
./cloud.exe cloud.f64 7 131072 360 2.5 189
python tools/spectrum/encode_cloud.py cloud.f64
python tools/qa/validate.py native --only cloud_optics --only rainbow
```

The intermediate file uses little-endian doubles in wavelength, size, angle order.
[cloud_angles.h](../../native/cloud_angles.h) defines 1,185 directions including both poles.
The disc convolution is performed before resampling. [encode_cloud.py](encode_cloud.py)
factorises the log phase at 95 wavelengths in 5 nm steps, reserving the 94 midpoints for
validation. The rank-20 fit stores two signed 16-bit matrices and one scale per factor.
[phase_profiles.h](../../native/phase_profiles.h) exponentiates the rows and normalises
the actual piecewise-linear interpolant in polar angle. Interpolation in wavelength
and across adjacent profiles preserves this normalisation.

* Increasing 65,536 radius samples to 131,072 changed 99.9% of the entries by at most
  0.141%, with the largest difference 0.233% at 180°. The held-out wavelength relative
  L2 was 0.0000712 after fitting, with maximum pointwise relative error 0.123%.
* The unnormalised, interpolated rows integrated to 1.000060–1.000338. After
  normalisation their first moment was about 0.844–0.869.
* [cloud_optics.cpp](../../tests/native/cloud_optics.cpp) compares against direct
  source-disc averages at nine angles, three radii and three wavelengths. It uses
  16,384 uniform radii up to 52 µm and no Legendre expansion. The maximum relative
  discrepancy was 0.70%. This includes quadrature error in the independent check.
  The test also integrates the runtime interpolants with Simpson quadrature.

## Ice crystals

[ice.cpp](ice.cpp) traces light through randomly oriented regular
hexagonal prisms. Plate, compact and column length-to-corner-diameter
ratios are 0.4, 1 and 2.25. Their projected-area weights are 1/4, 1/2
and 1/4. These are modelling choices. The [HaloCam
study](https://acp.copernicus.org/articles/22/15179/2022/) discusses
how cloud optical depth and crystal habit complicate inference from
a visible halo. The smooth fraction in this renderer is a control,
not a retrieval of ice content.

Uniform entry points over the surface and a cosine law for incident
directions give the required projected-area weighting without rejecting
misses. Rotate equivalent faces onto the positive x or z face. Sample
a five-dimensional Halton sequence, replayed at each wavelength. The
external reflection and every exit receive their unpolarised Fresnel
shares. Continue the remaining power inside the crystal, including
total internal reflection. Only angles are needed. Accumulate the
escaped mass in 1/40° bins, retaining forward transmission between
parallel faces. The prism index is the Cauchy fit used for block ice.
For the 60° and 90° paths see [Stull, chapter
22](https://www.eoas.ubc.ca/books/Practical_Meteorology/prmet/Ch22-Optics.pdf#page=13).

[encode_ice.py](encode_ice.py) uses equal geometric and diffraction
power in the large-particle, nonabsorbing limit. See the [ice cloud
scattering review](https://www.giss.nasa.gov/staff/mmishchenko/books/Book_1.pdf#page=469).
Approximate a silhouette by a circular aperture with the same area.
Average its intensity over projected radii 25–64 µm, uniform per
logarithmic interval by projected area. The identity
`d(J0² + J1²)/dx = −2 J1²/x` integrates this distribution without
introducing the oscillations of a small discrete set of sizes. The
finite source convolution uses the fraction of a scattering ring inside
the incident disc. Blur the geometric and aperture contributions by
0.085° for residual angular spread. The rough endpoint uses a broader
12° rotational blur on the geometric part only. This does not simulate
a particular measured population or facet microstructure.

To regenerate with a C++17 compiler and Python with NumPy, run from the repository root.

```sh
g++ -std=c++17 -O3 tools/spectrum/ice.cpp -o ice
./ice grid.f64 8 67108864 189
./ice check.f64 8 67108864 95 67108864
./ice between.f64 8 67108864 188 0 1
python tools/spectrum/encode_ice.py grid.f64 --check check.f64 --midpoints between.f64
```

Only the first run is needed to write [the
table](../../native/ice_phase_data.h). The optional second run advances
the ray sequence by the number of paths. The third offsets every
wavelength by 1.25 nm. Each binary is a sequence of rows of 7,201
little-endian doubles. The generator checks energy closure and limits
unescaped power per band to six parts per million. A 64 MiB batch of
incident rays is shared by the wavelength workers.

The 95 phase knots use steps of 2.5 nm through 480 nm, 5 nm through
590 nm and 10 nm thereafter. Narrow ultraviolet steps keep up with the
moving prism minima. The rank-40 log fit uses a separate angular grid
of the same length as the liquid table. The runtime renormalises its
piecewise linear function in solid angle before mixing. The same knot
intervals feed the 1 nm solar and lunar projection, the neutral observer
and the path wavelength lookup.

The following relative errors use positive scalar phase values across
both endpoints. The independent simulation is another estimate, not an
absolute calibration.

| Comparison | Relative L2 | 95th percentile | Maximum |
| --- | ---: | ---: | ---: |
| Disjoint Halton ranges, 95 wavelengths | 0.000011 | 0.002532 | 0.008639 |
| Compressed reconstruction at the 95 knots | 0.000090 | 0.000279 | 0.004139 |
| Remaining 94 wavelengths from the first run | 0.000086 | 0.000413 | 0.006028 |
| 188 additional midpoints | 0.000085 | 0.000343 | 0.007780 |

The native [cloud test](../../tests/native/cloud_optics.cpp) integrates
each interpolated phase independently. The largest ice integral error
was 5.7 × 10⁻⁸. Its 60° and 90° peaks lay at most 0.32° and 0.38°
outside the ideal minimum deviation. The GPU [spectral
test](../../tests/CloudSpectrumTest.java) checks the sign of the
smooth-minus-rough contrast at seven angles, for 450, 550 and 665 nm,
through both finite and infinite segments under sunlight and moonlight.

## Cloud scattering under a finite Moon

The solar tables already include a fixed angular disc. For a Moon with
an adjustable diameter, start from the point response to avoid integrating
the source twice. Run the liquid and ice generators above first. The last
two arguments on the first line select the nonuniform radius grid and
a zero-diameter source. Omitting the diameter keeps the fixed solar cap.

```powershell
./cloud.exe cloud_point.f64 7 131072 360 2.5 189 0 0
python tools/spectrum/encode_cloud.py cloud_point.f64 --point
python tools/spectrum/encode_ice.py grid.f64 --point --check check.f64 --midpoints between.f64
python tools/qa/validate.py native --only cloud_optics --only lunar_print --only cloud_shadow
```

The encoders write [liquid](../../native/cloud_source_data.h) and
[ice](../../native/ice_source_data.h) tables of rank 24 and 48.
The last two ice inputs are optional and only evaluate interpolation.
Here are the point-response errors before averaging over the disc.
Relative L2 sums squared residuals over the whole array, then divides
the Euclidean norm by that of the reference. The maximum uses the
relative error at each individual angle and wavelength.

| Validation set | Relative L2 | Maximum relative error |
| --- | ---: | ---: |
| Liquid, 94 reserved wavelengths | 0.0000948 | 0.001330 |
| Ice, 94 reserved wavelengths | 0.0001143 | 0.018923 |
| Ice, 188 additional midpoints | 0.0001014 | 0.022692 |

[The host kernel](../../native/atmosphere/cloud_source.h) integrates
piecewise-linear angular basis functions against the visible arc of a
spherical cap. It uses a three-point Gauss rule on each overlapping
interval and the same weights across wavelengths. It normalises the
result over the sphere before projecting into linear RGB. A narrow
spectral peak can give a signed primary at this step. Keep that signed
contribution for transport and apply the selected output transform
at the end.

Point responses are decoded on demand. The renderer caches the kernel
by angular size and crystal or liquid family, then interpolates between
the necessary profiles. Under moonlight the cloud calculation uses a
uniform disc. The visible Moon has phase and terrain detail. Legacy
snapshots with a zero angular field retain their original fixed cap.
The GPU [cloud test](../../tests/CloudSpectrumTest.java) also checks
finite and distant clouds under the 3.2° disc.

## Lunar surface and broadband response

Use the [NASA CGI Moon Kit](https://science.nasa.gov/svs/cgi-moon-kit/).
The developer tool verifies both SHA-256 digests before decoding. It uses
the 2025 16-bit sRGB colour mosaic and the floating-point LOLA elevation
grid in kilometres, both centred at longitude zero. Allow 130 MB outside
the repository for the source grids. They are unnecessary for mod builds.

```powershell
$dir = Join-Path $env:TEMP spectralgi-moon
New-Item -ItemType Directory -Path $dir -Force
$url = 'https://assets.science.nasa.gov/content/dam/science/cds/svs/a000000/a004700/a004720'
foreach ($file in 'lroc_color_16bit_srgb_4k.tif','ldem_16.tif') {
    Invoke-WebRequest "$url/$file" -OutFile (Join-Path $dir $file)
}
java tools/spectrum/LunarData.java $dir --check
python tools/spectrum/lunar.py
```

Use `--write` to regenerate the packed grid. The Python check reproduces
the reflection ratios used in `sky_solver.cu` from the solar samples
and [NIST JRES 118.020, Table 1](https://doi.org/10.6028/jres.118.020).
See [lunar.txt](../../src/main/resources/assets/spectralgi/lunar.txt) for credits.

## Unresolved stellar distribution

Install NumPy and OpenImageIO in a development environment. Download
the equatorial 4k EXR from [Deep Star Maps 2020](https://science.nasa.gov/svs/deep-star-maps-2020/).
It takes 36 MB. Use the specific grid below. Its SHA-256 is checked
before reading the values.

```powershell
$dir = Join-Path $env:TEMP spectralgi-sky
New-Item -ItemType Directory -Path $dir -Force
$url = 'https://assets.science.nasa.gov/content/dam/science/cds/svs/a000000/a004800/a004851'
Invoke-WebRequest "$url/starmap_2020_4k.exr" -OutFile (Join-Path $dir starmap_2020_4k.exr)
python tools/spectrum/galaxy.py $dir --check
```

Use `--write` to recreate `galaxy.bin`. This table is independent of the
point catalogue. See [galaxy.txt](../../src/main/resources/assets/spectralgi/galaxy.txt)
and [the sky model](../../docs/daylight.md#unresolved-light-and-the-moonless-sky).

## Entrained air in water

The [underwater phase](../../docs/water.md#submerged-air) comes from the
same Lorenz–Mie solver as the droplet tables, with air inside the sphere
and water outside. Generate a candidate separately from the checked-in
header. From the project root in PowerShell with a C++17 compiler and
Python 3.10 or later, run

```powershell
$dir = Join-Path $env:TEMP spectralgi-bubbles
New-Item -ItemType Directory -Path $dir -Force
g++ -O3 -std=c++17 -ffp-contract=off -DNOMINMAX -pthread tools/spectrum/bubbles.cpp -o "$dir/bubbles.exe"
python -c "from pathlib import Path; import subprocess,sys; p=Path(sys.argv[1]); s=subprocess.check_output([p/'bubbles.exe','4096','6','1'],text=True); (p/'bubble_curve.h').write_text(s,encoding='ascii',newline='\n')" $dir
git diff --no-index -- native/transport/bubble_curve.h "$dir/bubble_curve.h"
```

Arguments are the number of log-radius samples, worker threads and
angular quadrature resolution. Each thread evaluates entire wavelengths.
Diagnostics on stderr include the angular integral relative to the Mie
cross section. Compiler and math library differences can move the final
digits. Inspect the resulting phase and the proposal together. After
replacing the header, run

```powershell
python tools/qa/validate.py native --only bubbles --only bubble_transport --only entrainment
```

These tests cover normalization, inverse sampling and first-event
probabilities. Rebuild both the host library and device modules before
running the GPU checks.
