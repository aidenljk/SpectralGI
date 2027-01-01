# Spectral colour and reference materials

A saved RGB texel constrains three integrals of a spectrum. It leaves many possible
responses to a sodium lamp, a laser line or light transmitted through a leaf. A scene
can retain Minecraft's palette in white light and still distinguish these responses.

## Detector

Every spectral estimator and the [Java API](../src/main/java/dev/spectralgi/api/StandardObserver.java)
use the [CIE 1931 two-degree functions](https://doi.org/10.25039/CIE.DS.xvudnb9b).
Interpolate linearly between the 471 nodes from 360 to 830 nm. Sensitivity is zero
outside that interval. Paths sample continuous wavelengths. The final conversion
uses linear sRGB primaries and a diagonal white balance. For each channel, divide
by the integral of its signed response against unit radiance. A flat spectrum maps
to (1,1,1). Keep signed components through accumulation. A per-sample clamp
would bias e.g. a nearly monochromatic source.

`StandardObserver.rgb(nm)` returns the response per nm. Use `integrate` for a smooth
distribution. For discrete lines sum `power * rgb(wavelength)`. The native detector
can be altered by the `sensor` stage. [RayBatch](ray-queries.md) reports that effective
response. [ObserverTest](../tests/ObserverTest.java) checks the CIE column sums and
the 479 nm control point, and compares 60,176 GPU samples against Java. Maximum
component difference was 5.2 × 10⁻⁹ per nm. The previous analytic approximation
underestimated ȳ at 450 nm by about 12.6%.

## Daylight white balance

The built-in atmosphere under a high sun has a different white from
the flat detector reference. A horizontal matte gray card with equal
RGB codes of 118 at 60° solar elevation gave linear radiance
(0.6953, 0.7912, 0.7634) in the CPU spectral walk at 224 spp.
The corresponding red-to-green ratio stayed between 0.877 and 0.882
over an elevation sweep from 30° to 90° at turbidity 2.2.

With **Daylight white balance** enabled, the display uses diagonal
gains $Y(w)/w$ for $w=(0.879,1,0.965)$. This maps the reference card
to its own luminance. It is a fixed viewing choice and leaves the
path estimate, meter and signed EXR unchanged. Strength follows the
recorded daylight, with a smooth transition from zero at 15° to full
at 40°. It applies after bloom and before the post program, including
nonlocal reads. Moonlight, the legacy sky and programs overriding
`sky`, `key`, `illuminant`, `sky_bands` or `sensor` bypass the gains.

New game cameras enable this with the atmospheric sky. Use
`Environment.daylightBalance(boolean)` on third-party cameras.
The weather record carries the setting through scene capture. Legacy
records have the flag clear. [ExposureTest](../tests/ExposureTest.java)
checks the live display, post reads and CPU development against the
linear input.

## Display transform

**Preserve hue** in the terrain tab affects the live picture, PNGs and the
input to the optional shader pack tail. It is on for new in-game captures.
For the original per-channel response set `perceptualDisplay=false`. Older
cameras keep their original response until explicitly changed. The flag is
also available through `Environment.perceptualDisplay` and `--display` on
[headless tools](reconstruction.md#develop-an-existing-film). It is
independent of the light look. EXRs, exposure metering, path weights,
guide textures and denoiser inputs precede this operation.

A negative channel in linear sRGB can represent an ordinary spectrum. In a
288 × 162 underwater shot at 512 samples per pixel, 93.3% of pixels had a
negative red value after signed denoising. In the shallows the fraction
was 32.1%. All of these pixels had positive luminance. Clipping the red
channel at this point loses the differences between many of those hues.

For interchange, [export nonnegative linear RGB](reconstruction.md#export-nonnegative-linear-rgb)
from the finished composite. New photos with EXRs include this as `color.exr`.
That layer preserves positive luminance in linear light. The PNG also
uses the chosen display response described below.

[film.cuh](../native/film.cuh) applies a display transform designed for these
colours. It uses the 2021 [Oklab matrices](https://bottosson.github.io/posts/oklab/)
and the idea of a [constant-hue projection](https://bottosson.github.io/posts/gamutclipping/).
The tone curve, choice of lightness and radial compression below are specific
to this renderer. This is an SDR sRGB output, without an ACES or HDR display pipeline.

1. Start with signed linear RGB after exposure, bloom, night look and
   the program's `post` stage. For input peak `p`, work on `RGB / p`.
   Cube-root the three cone responses. The recorded standard observer gives
   positive responses across the spectral locus. Clamp impossible negative
   responses from other sources here. Black maps to black.
2. Let `l` be Oklab lightness cubed on that normalized input. The neutral
   function `F` follows the original rational curve through 1, then matches
   its first derivative and approaches display white. Roll-off controls
   the rate at which highlights enter this tail. Use the smaller of
   `F(lp)` and `l F(p)` as a constraint on `F(lp)`, with weight
   `0.74 / (1 + 0.11 p)`. This lets a luminous red pixel retain more colour
   at intermediate exposures and approach white at high exposures.
   Call the result `T`, the output lightness cubed.
3. Scale both chroma axes by 1.10 at fixed relative lightness. Along this
   constant hue ray, the inverse transform is a cubic in chroma scale `k`.
   Factor the result as `T (1 + d(k))`. Compute
   `q = max(max(-d(1)), T max(d(1)) / (1-T))`, the largest fractional
   excursion from neutral towards a face of the RGB cube.
4. Keep `k = 1` through `q = 0.70`. Above that knee reduce the excursion
   to `1 - 0.30² / (0.30 + q - 0.70)` with ten bracket refinements and
   a final interpolation. Apply the sRGB transfer function. The CPU PNG
   route uses the positive inverse of the legacy channel curve to pass
   this result through existing writers. FarField and ShaderPost can still
   exchange these values. Their inverse is a display proxy and cannot
   recover scene radiance.

[Native tests](../tests/native/film.cpp) sweep the 471 wavelengths at 1 nm,
449 exposure values and three roll-off settings. No reversal of Oklab
lightness was measured in these 634,437 evaluations. At output chroma
≥ 0.005, the maximum measured hue angle difference was 0.00056°. This
test uses the floating point output before 8-bit quantization, and does
not measure human perception. The largest error passing the 65,536
display levels through the interchange curve was 1.8 × 10⁻⁷ in encoded
sRGB. [FilmResponseTest](../tests/FilmResponseTest.java) also checks
the pack, PNG, OptiX and fallback routes and an unmodified linear readback.

## Reflectance from a texture

For an unlabelled diffuse surface use the bounded quadratic sigmoid of
[Jakob and Hanika (2019)](https://rgl.epfl.ch/publications/Jakob2019Spectral).
The following parameterization and solver are specific to SpectralGI.

* Work in linear light. Let `lo` and `hi` be the smallest and largest components,
  `d = hi - lo`, `e = min(lo, 1-hi)` and `s = d + 2e`. Grey is constant.
* Subtract `lo-e` from every channel and divide by `s`. Now the extremes sum to
  one. Only hue and `2e/s` remain. The inverse is a convex mixture with black or
  white and keeps every wavelength between zero and one.
* [The CPU solver](../native/reflectance_fit.h) uses the analytic double precision
  Jacobian of a 470-point quadrature. It follows fixed-hue paths out from grey.
  Complementary spectra have opposite polynomial coefficients. Copy the seam exactly.
* Store three float coefficients at 481 × 65 nodes (375,180 bytes). Concentrate
  nodes near the six corners and the saturated boundary. Interpolate at the shading
  point, then evaluate at each path wavelength. Embree and OptiX share the fit.

[Independent integration](../tests/native/reflectance.cpp) uses three Gauss nodes
per nm and 34,913 targets including greys, saturated edges and dark texels. Maximum
linear error was 0.000205. The 95th percentile error was 0.0566 of an 8-bit sRGB code
and the maximum was 0.290. On the 10,367 unique opaque colours in one forest
capture, using 470 midpoint samples, the previous and current maxima were 30.61
and 0.32 codes. That comparison includes the change of observer. It does not
measure perceptual fidelity under arbitrary illumination.

## Measured diffuse references

[Pigment](../src/main/java/dev/spectralgi/api/Pigment.java) exposes 31
[USGS Spectral Library Version 7](https://doi.org/10.5066/F7RR1WDJ) records.
The [catalogue](../src/main/resources/assets/spectralgi/pigments.txt) lists exact
file names and instrument codes. Every selected band is present. Reject no-data
sentinels, nonfinite values or out-of-range measurements instead of filling gaps.
The one Beckman record uses its nonuniform wavelength axis. The other 30 use
the ASD grid. Store the visible range as 16-bit unsigned reflectances in the
game jar and a 29,202-byte device table. The 1 nm grid does not imply 1 nm
instrument resolution.

For a measured curve `P` let `M` be its signed linear colour under equal energy.
Integrate the product of piecewise linear reflectance and sensor exactly on
each interval. Given a texel `C` after biome tint, AO and edits, let `d = C-M`.
Choose the smallest residual fraction `t` for which `M + d/t` lies in the
RGB cube. Start at zero and take the maximum over these bounds in each channel.

* Include `-d/M` when `M > 0`.
* Include `d/(1-M)` when `M < 1`.

At `t = 0` return the original measurement. Otherwise return

```text
(1 - t) P(λ) + t sigmoidSpectrum(M + d/t, λ)
```

The weight is computed once per shading point, independent of wavelength
and direction. Both terms are passive, and the integrated colour is `C`
up to the RGB fitting error. Pink petunia and yellow pansy have negative
green and blue components respectively. Keeping those signs is essential.
Clipping just the reference RGB would make the blend inconsistent with
the measurement. The maximum 8-bit error over another 34,913 targets
cycled through the catalogue was 0.290. The 95th percentile was 0.0584.

[Vanilla mappings](../src/main/java/dev/spectralgi/PigmentMap.java) are analogues.
A Minecraft poppy uses a red-orange geranium reference. Grass uses a reed.
A valid pack-authored `_s` map suppresses automatic assignment. Conductors,
glass, light sources and water keep independent models. The sample shapes a
diffuse lobe, including the colour budget shared between reflection and
transmission on foliage. No directional BRDF, BTDF or diffusion length is
inferred from the reflectance file. For a diffusion displacement retain a
shared pigment only if both endpoints agree, preserving reciprocity.
The live RGB estimator uses the matched texel colour. Enable live spectral
transport or use the offline renderer to see spectral differences.

A scene stores `0x40 + code` in the high byte of supported material words.
IDs 1–31 are defined for opaque surfaces, cutouts and built-in diffusion.
Authored diffusion uses these bits for its sprite key. Old scenes remain
generic unless a [graphics program](extensions.md) selects a reference.
[PigmentTest](../tests/PigmentTest.java) reads a saved chart, recreates it
with `tag` and `pigment` instructions, and checks a metal and a diffusion
profile. The 60,224 ray results per chart agreed on reflectance and
evaluated scattering. The largest absolute difference across 1,881 oak
samples and the quantized source was 3 × 10⁻⁸.

### Two white lights

The [three-band example](../examples/packs/three-band.sgi) replaces all
emitters with a synthetic white spectrum. The three Gaussian bands have
centres at 465, 525 and 670 nm and a half-width at 1/e of 6 nm. To obtain
the coefficients, integrate each band with `StandardObserver.integrate`.
Put the three RGB results into the columns of a 3 × 3 matrix. Solve for a
nonnegative combination with target (1,1,1). The red component needs much
more radiant power than the green one. This is a test source, independent
of the spectrum of any particular lamp.

`python tools/qa/validate.py gpu --only PigmentTest` evaluates the pack
through ray queries and integrates the response at 0.25 nm spacing with
Simpson's rule. It gave (0.9999999, 0.9999999, 1.0000000). The test assigns
each of the 31 references in turn to the same RGB texel. The largest
absolute change from the generic reconstruction under equal-energy white
was 0.000030 in linear RGB. Under the three bands it was 0.28637 for
petunia. This measures the reflected spectrum of that test swatch,
before the directional factors, lighting geometry or tone curve.

For a photograph, use one [greenhouse capture](testing.md#a-greenhouse-for-material-tests)
for the entire comparison. Keep the seed and exposure fixed. Compare
the three-band pack to a copy with `pigment = 0` appended. Repeat with a
pack containing just `spectralgi 1` and `illuminant = 1`, each on its own
line. Check linear region totals in `beauty.exr`. A path with multiple
surface interactions can distinguish the reflectances even under flat
input. After one bounce the incoming spectrum at the next surface is
already coloured.

## Measured light and paint

Use a standalone .sgi file from the examples or bake one from a local CSV.
The archive embeds all the samples, including in scene captures. No network
access, plugin JAR or CSV reader runs in the game.

| Pack | CIE reference | Source samples | Linear RGB at unit luminance |
| --- | --- | --- | --- |
| [LED-B3](../examples/packs/cie-led-b3.sgi) | [Typical LED lamps](https://doi.org/10.25039/CIE.DS.vgssnyfg) | 380 to 780 nm at 5 nm | 1.168872, 0.987142, 0.630114 |
| [FL11](../examples/packs/cie-fl11.sgi) | [Typical fluorescent lamps](https://doi.org/10.25039/CIE.DS.ukaymjdn) | 380 to 780 nm at 5 nm | 1.185078, 0.986260, 0.591122 |
| [HP1](../examples/packs/cie-hp1.sgi) | [High pressure discharge lamps](https://doi.org/10.25039/CIE.DS.f6rvvnev) | 380 to 780 nm at 5 nm | 2.277748, 0.721138, -0.000103 |

Each reference describes a type of lamp. Treat the ordinates as relative
power on the published grid. They do not resolve finer emission lines or
specify absolute electrical power. The three examples replace the spectrum
of every existing local emitter, retain the original incoming linear RGB
luminance at each texel and leave sky and key radiance unchanged. The colour
of daylight mixed with that light will still depend on the material. The
`wavelength` hint applies to the whole scene. Remove it to compare with the
default wavelength distribution under strong daylight.

The [converter](../tools/spectrum/curves.py) uses only the Python standard
library. It includes 41 CIE column names. A download only happens with
`--fetch`. Use a separate cache directory for the originals.

```sh
python tools/spectrum/curves.py --cie LED-RGB1 --cache path/to/cie --fetch --guide --output lamp.sgi
python tools/spectrum/curves.py --examples --cache path/to/cie --fetch --check
python tests/reference/lamps.py path/to/cie
python tools/qa/validate.py gpu --only SpectralPackTest
```

For a local measurement, use two columns in wavelength order. A header
`wavelength_nm,value` is optional. Input wavelengths must lie within 360
to 830 nm. Reflectances are fractions in [0,1]. Relative power must be
nonnegative. Without `--step`, the input grid must be uniform. Explicit
resampling uses linear interpolation on the requested grid, which must
include both endpoints. Keep a fine grid when modelling narrow lines.

```sh
python tools/spectrum/curves.py --csv paint.csv --kind reflectance --tag 17 --output paint.sgi
python tools/spectrum/curves.py --csv light.csv --step 1 --kind sky --output sky.sgi
```

Set the material tag separately, e.g. with a `tag` stage in the same pack
or an overlay. Without `--tag`, the reflectance curve replaces the diffuse
substrate on all applicable surfaces. See the [stage definitions](extensions.md#tabulated-spectra).
The sky, key and lamp options normalize the imported spectrum to unit
luminance for the stock observer. Integrate the product of the piecewise
linear power and sensor curves over each interval split by either grid.
The table above uses independent midpoint quadrature at 0.002 nm.
Signed components outside the display gamut are valid.
With a uniform white source filling the view, 128 samples per pixel and
64 by 40 pixels, the largest error over all three packs and CPU, GPU and
live spectral walks was 0.00098 per channel after division by the source
luminance. The largest luminance deviation was 0.067 percent.

CIE (2018) distributes the three lamp tables under
[CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). The
generated examples carry attribution, changes, DOI and the same licence.
Preserve these notices when sharing the converted spectra.

## Transmitting volumes

Clear glass, ice and water have coefficients per unit distance. Use a
nonnegative partition of unity for their absorption. The [fitter](../tools/spectrum/absorption.py)
constrains the observer applied to the three cubic spline basis curves
to the identity. This matches the derivative at zero thickness and preserves
neutral attenuation. Fit finite optical depths jointly. Keep the same
coefficient throughout a path so successive segments multiply correctly.
For water, apply the pure-water absorption floor before the pack's `water`
override. A stained glass dye specifies a one-block transmittance and uses
the negative log of its fitted transmission spectrum.

Three-point Gauss integration measured a maximum error of 7.6 × 10⁻⁸
in the identity constraint. In the [slab check](../tests/native/probe.cpp)
with coefficients (0.30, 0.085, 0.045) at 16 blocks, the maximum absolute
transmittance error fell from 0.081812 (radiance fit) or 0.076371
(one-block fit) to 0.025513. This isolates the coefficient model, before
pure-water absorption, scattering, refraction or any artistic override.

## Reproduction

The jar already contains the tables. These maintenance commands check their
provenance and reproduce the measured subset. Use distinct paths outside the
checkout for the two downloads.

```sh
python tools/spectrum/observer.py path/to/CIE_xyz_1931_2deg.csv --fetch --check
python tools/materials/pigments.py path/to/ASCIIdata_splib07a.zip --fetch --check
python tools/qa/validate.py native --only reflectance
python tools/qa/validate.py gpu --only PigmentTest
```

CIE [data terms](../src/main/resources/assets/spectralgi/observer.txt) cover the
observer and derived numerical tables. The USGS
[archive](https://data.usgs.gov/datacatalog/data/USGS%3A586e8c88e4b0f5ce109fccae)
is marked CC0 1.0. No resource pack, game jar or Unreal Engine code is required
to regenerate these data.
