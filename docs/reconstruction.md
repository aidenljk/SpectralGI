# Signed film and reconstruction

The response to one wavelength can have negative linear RGB components. For instance, a camera
that records only X has a *negative* green response. Clipping that channel before averaging
adds energy and can turn a saturated cyan pool grey. The path integrators, film sums and
reference EXRs retain the signs. The neural filter has a working space of
its own. Use [nonnegative linear RGB](#export-nonnegative-linear-rgb) for
tools that expect positive image data.

## Export nonnegative linear RGB

With EXR output on, new photos include **`color.exr`** by default. It is
the scene-linear image after optional denoising and weather composition,
before exposure, bloom, the display transform and shader pack post.
`render.txt` records the source layer and transform. Keep the original
`beauty.exr`, signed `denoised.exr` and compositing layers for further work.

* Photos accept `--color-exr off`. PNG-only output skips all EXRs.
* Movies can request `--color-exr on` for `frame-NNNNN-color.exr`. It is
  off by default. One extra 3840 × 2160 float RGB layer occupies about
  95 MiB per frame. The still and movie settings are independent.
* For an existing SpectralGI RGB EXR, choose a new output path. The
  converter needs Java 21 or newer and runs without a GPU.

```powershell
$rgb = @('-cp','build/libs/spectralgi-0.6.0.jar','dev.spectralgi.Headless','rgb')
java @rgb beauty.exr linear.exr
java @rgb denoised.exr pixels.npy
java @rgb composite.exr linear.pfm
```

The [PowerShell batch converter](../tools/Convert-LinearRgb.ps1) accepts a list of files
or a pipeline. Run from the release folder or a built checkout. Use `-WhatIf` for a
dry run. The script checks all output names up front. A corrupt input stops the
batch and leaves any files already converted. Each Java process uses at most
64 MiB of heap. Use `-Jar` for a specific mod build and `-Java` for its runtime.

```powershell
.\tools\Convert-LinearRgb.ps1 -InputFile beauty.exr,denoised.exr -OutDirectory .\positive -Format npy
Get-ChildItem .\renders -Recurse -File -Filter beauty.exr | .\tools\Convert-LinearRgb.ps1 -WhatIf
```

The default is a sibling with the suffix `-rgb.exr`. With an explicit output
directory each basename must be unique. The input format is uncompressed,
32-bit scanline RGB as written by SpectralGI. A NumPy array is
little-endian float32, top row first, with shape `(height,width,3)`
and channel order RGB. PFM uses the bottom row first. The Java
`FilmImage.rgb(path)` reader returns the signed bottom-up source.
Use `nonnegativeRgb()` for a converted copy or `saveRgb(path)` to export.
For an existing file, `FilmImage.convertRgb(source, destination)`
and the `rgb` command only keep a scanline and the EXR offset table
in memory. They write a temporary file and publish the destination
after checking all scanlines. Choose a new output path.
Avoid running the conversion on normals, masks or signed differences.

```python
import numpy as np
image = np.load("pixels.npy", mmap_mode="r", allow_pickle=False)
assert np.isfinite(image).all() and (image >= 0).all()
red = image[..., 0]
```

The conversion targets the renderer's linear Rec.709 primaries. It
preserves in-gamut pixels including highlights above 1. If a channel
is negative, compute `m = min(R,G,B)` and
`Y = 0.2126 R + 0.7152 G + 0.0722 B`. For positive Y the new triple
is `(RGB − m) × Y / (Y − m)`. This is the first boundary on the line
from the neutral point at the same luminance towards the original colour.
Nonpositive Y becomes black. Use the signed file if later stages will
change primaries, mix exposures or average frames. The mapping is
nonlinear and a later colour matrix can introduce negatives again.

## Working space

[reconstruction.cuh](../native/live/reconstruction.cuh) defines two reversible matrices.
For the standard observer, project each row of the RGB identity onto the intersection of

* the plane where its components sum to one (neutral preservation),
* one half-space for each normalized monochromatic response at integer wavelengths from
  360 through 830 nm and each positive RGB axis, with a small numerical margin.

Linear interpolation and non-negative mixtures preserve these inequalities.
[The native test](../tests/native/reconstruction.cpp) checks the solution, all wavelengths and
the inverse. A programmed sensor can output arbitrary non-negative XYZ. Its transform goes back
to equal-white XYZ with a small contribution from the other axes. Transform radiance, diffuse
and specular guides consistently. Leave normals, motion, alpha and depth alone. Invert before
metering or developing the image. The model and reconstruction filters remain approximate.

* Interactive spectral Ray Reconstruction uses this transform for the full shot.
  Ordinary RGB and the unfiltered reference estimator are unchanged by this stage.
  The non-DLSS interactive OptiX path retains its previous treatment. In a trial with
  a constant transform at 640 by 360, aligned green frame differences during a turn
  went from 4.40 to 7.12 underwater and from 5.16 to 6.10 in the shallows.
* OIDN uses its ordinary pass for a non-negative film. For signed standard-observer
  input, [FilmGamut](../native/oidn.h) estimates the negative share of each pixel,
  blurs the mask with two separable radius-three boxes and blends across a four
  percent transition. Mixed images require two colour and albedo passes and share
  one prefiltered normal. A fully affected film or signed custom sensor takes one
  transformed pass. This can improve colour while still smoothing fine glints.
* OptiX temporal cinema considers an 8 by 8 patch affected if its missing energy
  after clipping exceeds two percent of its positive energy. If such patches cover
  more than one percent of the frame the shot switches to the observer transform.
  This keeps isolated spectral sampling noise from selecting a different filter on
  every frame. A detector or post stage takes precedence. Changes of coordinates
  or gaps in the sequence invalidate the internal history. The separate 2x upscaler
  and offline Ray Reconstruction keep the spectral transform throughout.
* An active `post` stage can read signed `value` and `tap(uv)`. The final
  display transform bounds the result. Keep the linear master for later grading.

## Display measurements

These are errors in 8-bit display code values on captured Minecraft scenes with
manual exposure 1.45. They measure reconstruction, including bias, smoothing and
noise. An independently sampled finite reference also contains noise.

Interactive Ray Reconstruction used flags 1039, mode 2, 853 by 480 into 1280 by 720,
84 frames and a 32-frame measurement interval. The reference used flags 1061
at 640 by 360 and 512 samples. Each 2 by 2 block of the displayed reconstruction
was averaged before measuring RGB mean absolute error (MAE).

| Capture | Previous MAE | Signed MAE |
| --- | ---: | ---: |
| Diving | 17.58 | 8.69 |
| Shallows | 14.61 | 10.07 |
| Loft | 4.94 | 4.36 |
| Greenhouse | 7.25 | 6.46 |
| Waterfall rim | 17.41 | 14.66 |
| Rain walk | 2.02 | 1.41 |

Frame differences in a stationary view went from 4.061 to 0.195 underwater and
1.787 to 0.184 in the shallows. Over an eight-degree turn in 72 frames, aligned
green MAD changed from 5.84 to 4.01, 3.96 to 2.38 and 0.73 to 0.74 in the loft.
The corresponding final-frame RGB differences from a still at the same pose
went from 14.08 to 5.58, 8.58 to 6.38 and 3.15 to 2.75.

Offline PT used 288 by 162, the light look, the same raw film for both OIDN versions,
and a 2048-sample reference with an independent seed. Entries are old and new MAE.

| Capture | 8 spp | 64 spp | 512 spp |
| --- | ---: | ---: | ---: |
| Diving | 10.72 / 7.76 | 6.47 / 5.77 | 4.74 / 4.51 |
| Shallows | 22.38 / 13.87 | 13.27 / 10.29 | 8.12 / 7.74 |
| Greenhouse | 9.46 / 9.08 | 5.98 / 5.96 | 4.34 / 4.35 |
| Loft | 4.78 / 4.76 | 3.22 / 3.22 | 2.35 / 2.35 |

For each cinema mode, 16 static frames used distinct seeds and eight samples per
pixel. The table averages the final eight frames. Downsample the 2x reconstruction
by averaging each 2 by 2 display block. The last pair measures adjacent frames.

| Capture | Temporal MAE | 2x MAE | Temporal frame MAD |
| --- | ---: | ---: | ---: |
| Diving | 11.34 / 5.95 | 9.28 / 5.99 | 2.87 / 1.23 |
| Shallows | 20.77 / 10.94 | 18.95 / 10.72 | 2.45 / 2.18 |
| Greenhouse | 7.70 / 7.70 | 7.51 / 7.34 | 1.91 / 1.91 |
| Loft | 4.21 / 4.21 | 4.67 / 4.57 | 1.14 / 1.14 |

An unconditional transform increased the greenhouse temporal frame MAD to 2.67
and loft to 1.31. The patch test above avoids both regressions in these shots.
Use [the regression guide](testing.md) for the signed detector, spatial filter
and movie tools. Turn tests and static tests answer different questions.

## Develop an existing film

A film and the settings used to display it can be kept separately. The
`develop` command changes the display without tracing another ray. Use
Java 21 or newer and run from the checkout in PowerShell.

```powershell
$head = @('--enable-native-access=ALL-UNNAMED','-cp','build/libs/spectralgi-0.6.0.jar','dev.spectralgi.Headless','develop')
java @head denoised.exr still.png --view harbour.sgscene --look on
java @head beauty.exr proof.png --view harbour.sgscene --denoiser oidn --weather weather.exr --display perceptual
java @head frame.aov close.png --exposure 1.45 --pack examples/packs/lens.sgi
```

Supply a **new** PNG path. Inputs keep their original linear values.
The reader accepts the uncompressed scanline float RGB and premultiplied
RGBA files written by SpectralGI. It does not handle arbitrary OpenEXR
variants, including the ZIP half masters of the cinema upscaler.

- A `.aov` film supplies its recorded exposure, guides and, for newer
  recordings, camera settings. A bare EXR starts at unit gain with a
  neutral camera. Use `--view scene.sgscene` or `--view frame.aov`
  to restore settings and gain. Reading a view skips loading meshes and
  textures onto the GPU. Use the view that captured the film.
- `--exposure` sets an absolute nonnegative multiplier. `--look on`
  enables the optional light look. The look and denoising default to off.
  `--display classic|perceptual` overrides the recorded [transform](colour.md).
- `--denoiser oidn` takes the guides in a cinema frame. For an EXR it
  looks for `albedo.exr` and `normal.exr` alongside the source. With
  `--view` the camera basis converts the photo's world-space normal to the
  same guide as a cinema AOV. Use `--normal-space view` for an already
  transformed EXR. With no view the input guides pass through unchanged. Override
  both with `--albedo` and `--normal` together. Use the original beauty
  pass. Applying a second denoise to a finished image can smear detail.
- `--weather` composites a separate premultiplied weather pass over the
  clean film after denoising. Do this once. Skip it if weather is already
  in the beauty pass.
- The view can carry a recorded display program. `--pack none` removes it.
  An external pack for this command may define only `post`. A change to
  transport, materials, sensor response or shutter requires a new render.

Java callers can use [FilmImage](../src/main/java/dev/spectralgi/FilmImage.java)
to read, denoise, composite and develop linear planes in memory. Row zero
is the bottom edge. Arrays are interleaved and caller-owned. The methods
leave the original planes intact. Processing uses the native library and
can run outside Minecraft without loading an OptiX scene.

The standalone [Film Desk](../tools/film/desk/README.md) provides an
interactive view of these operations. It can compare a saved PNG with
a fresh development, inspect signed RGB and switch an external post stage
without starting Minecraft or sending another ray to the GPU.

## Small stellar sources in film

A single star can look like an isolated Monte Carlo outlier, even at
hundreds of samples. For pinhole photos and cinema frames the renderer
projects each visible HYG source to an ellipse on the film. The Jacobian
accounts for off-axis stretch and film shift. The response includes the
current spectrum, horizon extinction, cloud transmission, mist and the
camera filter. A 16 by 16 quadrature covers just the overlap of the
four-sigma footprint and pixel filter. A nonzero albedo or normal
keeps a surface or a mixed edge out of this operation. No extra light
is applied to a reflected star.

OIDN and OptiX temporal processing subtract this estimate from their
working input, filter the residual and restore the estimate in the output.
The temporal history keeps only the residual and resets when the mode
changes. The raw EXR, AOV and surface guides remain unchanged. This is
a display reconstruction, with the usual limitations of a first-surface
mask and the local approximation of cloud transmittance over a small
stellar footprint. Finite aperture, camera media, active fog, custom
sensors, custom illuminants, a replacement sky and external integrators
use ordinary denoising. A separate additive `airglow` can coexist with
the catalogue.

Keep `beauty.sgstars` with the raw EXR, or `frame-00000.sgstars` with the
corresponding EXR or AOV. The file is optional. `Headless develop`,
`FilmFrame.denoise(path)` and the path-aware `FilmImage.denoise` load it
only for the matching dimensions and raw pixel checksum. Moving an old
film without its companion is fine. An invalid or truncated companion
raises an I/O error. The reader verifies the length, values, filter
radius and checksum before projecting. The checksums catch stale files
and accidental damage. `SPECTRALGI_STAR_LOG=1` logs the camera conditions
and source count during capture.

A 1280 × 720 forest lake under the auroral lines pack supplied a mask
of catalogue positions. In the top third of the image, against an independent
1,536-sample raw image, linear brightness RMS error near these positions fell from
0.001755 to 0.000458 at 12 samples and from 0.001110 to 0.000376 at 192
samples. The raw images matched byte for byte. In a 2.7° pan over nine
960 × 540 frames at 24 samples, display luma RMS inside 1.75 pixels of
the selected stars fell from 7.94 to 4.36 in 8-bit units against a
576-sample reference. At their positions two frames earlier, excluding
current stars, RMS was 3.76 and 3.75. These are scene-specific checks.

## Dark adaptation

The live meter works in stops. It integrates the central part of a
log-luminance histogram and a separate bright interval. Its automatic
key ranges from 1/16 to 128. Both the key and the highlight guard precede
the EV adjustment, so an extra stop still doubles a 128× night exposure.
The final automatic multiplier has a safety limit of 4096. A positive
manual exposure supplies the multiplier directly.

At 60 Hz the meter closes 3.5% of the gap each frame when adapting to
darkness, 7% in the other direction. During play the exponential step
uses frame time clamped to 1–200 ms. Headless frame sequences use a fixed
1/60 second step for repeatable comparisons.

With **Light look** and HYG stars or lunar phases, a smooth shadow lift
fades in as the sun drops below the horizon. At full night strength
the display-linear luminance after exposure gains a term proportional to
`Y / ((Y + 0.0005) × (1 + Y / 0.035))`. This preserves zero. It fades
out completely at 0.15 so it leaves bright lamps alone. It shares the
cool night tint's strength control. The effect is an artistic aid on
a monitor. Only the display path, including post-process taps, sees it.
The meter, guide buffers and linear films retain the original light.
To compare, develop the same film with its recorded view and switch
`--look on` and `--look off`.

The native meter test sweeps 10,001 highlight histograms, 10 to 360 Hz
adaptation and 16,385 shadow levels. `ExposureTest` drives a dim synthetic
sky through the GPU, a post tap and photo development.

### Night lake check

A 1600 × 900 clear-sky view of the same forest lake gave the following
8-bit luminances. The sun tilt was 53°, the Starlight control 1 and the
camera faced south at midnight. These are display values for selected
regions. The comparison includes a small correction to the local
outlier rejection in the diffuse star map.

| Phase | Sky median before → after | Trees median before → after |
| --- | --- | --- |
| Full | 77.0 → 80.1 | 4.6 → 24.6 |
| New | 26.6 → 40.2 | 0.0 → 12.1 |

A second check replayed the same raw capture with only the response
change, at 1280 × 720 with DLSS mode 2 and flags 1039. Over a 6° turn in
32 frames the motion-aligned green mean absolute difference changed from
0.120 to 0.223 on the new moon and 0.336 to 0.302 on the full moon.
The lifted shadows make noise more visible. At rest the new moon RGB mean
absolute frame difference rose from 0.003 to 0.015 on the 8-bit scale.
