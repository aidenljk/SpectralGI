# Spectral transport experiments

These are development measurements on a single RTX 5060 Laptop GPU, driver 621.47. The water
guide comparisons change one setting inside one binary. Scene hashes identify local captures.
Absolute frame times depend on the machine, scene, power budget and driver.

The [daylight study](daylight.md) covers spectral radiometry, the sky solver, and the independent CPU reference.

## Through a water interface

A camera vertex in water proposes a continuation towards the solar disc. The proposal blends
a broad lobe with the image of the finite disc under the local Jacobian of the wave slopes.
The integrator still traces the ray, including absorption, interfaces and occlusion. A
missed root can increase variance. It does not transfer ownership of that path to a root finder.

The bidirectional walk uses the actual proposal density for throughput. Its common MIS
reference density is shared between competing strategies. A strong inverse can lower
throughput by five orders of magnitude while making the next event very likely to hit the
sun. Roulette therefore estimates survival from the larger of the ordinary and guided
throughputs and divides by the actual survival probability.

For a key light followed by delta events and an underwater vertex, the camera escape and
light-side recurrence use reciprocal versions of one score. The score is a function of
the incident direction and the distant source at the shared vertex. It has no dependence
on the sampled branch, Newton convergence, or which wavelength reached that vertex.
Adaptive has a separate particle partition and does not apply this score.

### Reading the tables

The test in [PacketBench](../tests/PacketBench.java) uses the raw floating-point film at
320 x 180. It measures sample variance across independent seeds per pixel, divided by
the square of the larger of the pixel's mean Y and 5% of the frame mean Y. Results are
averaged across pixels. RGB averages the three channel variances. Chroma averages the
variances of R-G and B-G. These are noise metrics. They cannot measure bias.

Each entry is B/A for two pairs in order, first AB, then BA with fresh seeds. Values
below 1 in a variance column favour B. Iterations report completed work at the requested
time budget, rounded up to the end of a batch. The Y column compares the raw frame
means. Very short runs of the older light-tracing strategy are dominated by rare events.
The two orders are printed separately, including regressions.

For a new comparison, use a new output directory and close other GPU workloads.

```powershell
python tools/bench/packets.py --out $out --jar $jar --test partition --mode 2 `
    --ms 1000 --runs 7 $diving $shallows $noon $reef $water
```

The script records the binary and scene digests, GPU state and each arm's measurements
in `summary.json`. Modes 0, 2 and 3 select PT, BDPT and VCM. The following captures and
intermediate binaries were used in the measurements below.

### PT through a finite disc, guide 1 to 2

`--test solar --mode 0 --ms 800 --runs 6` with JAR SHA-256 prefix `4cbd1b428e2e`.

| Capture | Iterations | Mean Y | Y variance | RGB variance | Chroma variance |
| --- | --- | --- | --- | --- | --- |
| shallows | 0.981 / 0.969 | 1.000 / 0.999 | 0.735 / 0.738 | 0.742 / 0.708 | 0.731 / 0.698 |
| diving | 1.000 / 0.962 | 0.999 / 1.001 | 0.675 / 0.706 | 0.586 / 0.605 | 0.524 / 0.541 |
| underwater-noon | 1.000 / 0.961 | 1.001 / 0.998 | 0.037 / 0.038 | 0.038 / 0.039 | 0.037 / 0.039 |
| reef | 0.950 / 0.939 | 0.996 / 0.998 | 0.125 / 0.124 | 0.033 / 0.033 | 0.026 / 0.026 |
| water | 0.968 / 0.987 | 1.000 / 1.000 | 1.027 / 0.996 | 1.032 / 0.975 | 1.030 / 0.959 |

### BDPT camera proposal, guide 1 to 2

`--test solar --mode 2 --ms 1000 --runs 7` with JAR SHA-256 prefix `2ac722a700a3`.

| Capture | Iterations | Mean Y | Y variance | RGB variance | Chroma variance |
| --- | --- | --- | --- | --- | --- |
| diving | 0.904 / 0.905 | 0.839 / 0.957 | 0.847 / 0.830 | 0.746 / 0.732 | 0.751 / 0.736 |
| shallows | 1.000 / 0.969 | 0.897 / 0.823 | 0.925 / 0.954 | 0.334 / 0.256 | 0.335 / 0.253 |
| underwater-noon | 0.922 / 0.967 | 1.130 / 1.043 | 0.992 / 0.995 | 0.762 / 0.723 | 0.761 / 0.720 |
| reef | 0.935 / 0.915 | 0.993 / 1.115 | 0.917 / 0.932 | 0.709 / 0.677 | 0.708 / 0.676 |
| water | 1.000 / 0.981 | 1.000 / 1.003 | 1.000 / 1.030 | 1.052 / 0.575 | 1.078 / 0.518 |

### BDPT MIS partition, guide 2 to 3

`--test partition --mode 2 --ms 1000 --runs 7` with JAR SHA-256 prefix `3ed3af4080b2`.

| Capture | Iterations | Mean Y | Y variance | RGB variance | Chroma variance |
| --- | --- | --- | --- | --- | --- |
| diving | 1.022 / 1.000 | 1.033 / 0.990 | 0.749 / 0.750 | 0.053 / 0.045 | 0.040 / 0.034 |
| shallows | 1.022 / 0.979 | 1.006 / 0.996 | 1.115 / 1.149 | 0.581 / 0.618 | 0.569 / 0.614 |
| underwater-noon | 1.021 / 0.959 | 0.998 / 0.984 | 0.455 / 0.474 | 0.012 / 0.012 | 0.007 / 0.007 |
| reef | 1.039 / 0.985 | 1.035 / 0.868 | 0.711 / 0.740 | 0.040 / 0.044 | 0.031 / 0.034 |
| water | 1.029 / 1.005 | 1.000 / 1.000 | 0.977 / 0.998 | 0.665 / 0.914 | 0.610 / 0.895 |

### BDPT camera score, guide 3 to 4

`--test concentrate --mode 2 --ms 1000 --runs 7` with JAR SHA-256 prefix `3ed3af4080b2`.

| Capture | Iterations | Mean Y | Y variance | RGB variance | Chroma variance |
| --- | --- | --- | --- | --- | --- |
| diving | 1.000 / 1.000 | 1.001 / 0.999 | 0.957 / 0.952 | 0.855 / 0.898 | 0.814 / 0.875 |
| shallows | 1.011 / 1.000 | 1.000 / 1.000 | 0.995 / 1.003 | 1.004 / 1.001 | 1.005 / 1.001 |
| underwater-noon | 1.000 / 1.000 | 1.000 / 1.000 | 0.892 / 0.892 | 0.727 / 0.723 | 0.545 / 0.544 |
| reef | 1.000 / 1.000 | 0.999 / 0.999 | 0.966 / 0.968 | 0.849 / 0.839 | 0.811 / 0.800 |
| water | 1.010 / 0.995 | 1.000 / 1.000 | 0.992 / 1.003 | 0.990 / 1.007 | 0.991 / 1.008 |

### VCM MIS partition, guide 2 to 3

`--test partition --mode 3 --ms 1000 --runs 7` with JAR SHA-256 prefix `3ed3af4080b2`.

| Capture | Iterations | Mean Y | Y variance | RGB variance | Chroma variance |
| --- | --- | --- | --- | --- | --- |
| diving | 1.022 / 0.977 | 1.088 / 1.031 | 0.527 / 0.546 | 0.028 / 0.035 | 0.020 / 0.027 |
| shallows | 1.022 / 0.997 | 0.996 / 0.982 | 0.801 / 0.800 | 0.041 / 0.041 | 0.042 / 0.041 |
| underwater-noon | 1.063 / 0.992 | 1.011 / 1.000 | 0.191 / 0.187 | 0.010 / 0.009 | 0.007 / 0.006 |
| reef | 0.977 / 1.009 | 0.944 / 0.962 | 0.576 / 0.570 | 0.025 / 0.024 | 0.019 / 0.018 |
| water | 0.986 / 0.994 | 1.001 / 1.000 | 0.964 / 0.956 | 0.455 / 0.450 | 0.406 / 0.398 |

### VCM camera score, guide 3 to 4

`--test concentrate --mode 3 --ms 1000 --runs 7` with JAR SHA-256 prefix `3ed3af4080b2`.

| Capture | Iterations | Mean Y | Y variance | RGB variance | Chroma variance |
| --- | --- | --- | --- | --- | --- |
| diving | 0.987 / 0.995 | 1.001 / 0.999 | 0.943 / 0.936 | 0.870 / 0.844 | 0.827 / 0.797 |
| shallows | 0.978 / 0.988 | 1.003 / 1.009 | 0.992 / 0.980 | 1.022 / 0.956 | 1.021 / 0.953 |
| underwater-noon | 0.957 / 1.013 | 1.002 / 1.001 | 0.706 / 0.664 | 0.473 / 0.460 | 0.289 / 0.285 |
| reef | 1.024 / 0.968 | 0.999 / 1.001 | 0.933 / 0.974 | 0.833 / 0.867 | 0.798 / 0.821 |
| water | 1.029 / 1.023 | 0.999 / 0.999 | 0.975 / 0.981 | 0.964 / 0.965 | 0.970 / 0.961 |

### BDPT on guide 4, full entry branching versus one hero

`--test wavelengths --mode 2 --ms 1000 --runs 7` with JAR SHA-256 prefix `3ed3af4080b2`.

| Capture | Iterations | Mean Y | Y variance | RGB variance | Chroma variance |
| --- | --- | --- | --- | --- | --- |
| shallows | 0.674 / 0.683 | 0.947 / 0.997 | 1.209 / 1.204 | 0.780 / 0.666 | 0.782 / 0.661 |
| water | 0.770 / 0.756 | 0.997 / 1.002 | 1.200 / 1.214 | 1.059 / 1.023 | 0.972 / 0.913 |
| diving | 0.992 / 1.000 | 1.000 / 1.000 | 1.004 / 1.000 | 1.010 / 1.000 | 1.011 / 1.000 |

The stronger score was retained. It helped most with the diving, noon and reef captures.
The shallows remain difficult for BDPT. Splitting all wavelengths at entry improved
RGB variance there, but both orders increased luminance variance by about 20% and
lost more than 30% of the iterations. Full entry branching remains a diagnostic option.

### Longer comparison

The next table checks the mean radiance of BDPT against an independent estimator.
It uses the same scene and lens. Both arms use spectral dispersion, water volumes and
a box filter of radius 0.5. Guiding through the solar disc is enabled, manifold
connections are off. PT ran for 24 seconds, BDPT for 45 seconds. The last column gives
the extrema over a grid of 4 x 3 regions. This is a consistency check at finite sample
count. The two columns have different budgets.

| Capture | PT mean Y | BDPT mean Y | Ratio | Regional ratios |
| --- | ---: | ---: | ---: | --- |
| diving | 0.087954 | 0.087938 | 0.999815 | 0.9944 to 1.0023 |
| shallows | 0.096545 | 0.096176 | 0.996177 | 0.9819 to 1.0028 |
| underwater-noon | 0.580494 | 0.580319 | 0.999699 | 0.9972 to 1.0020 |
| reef | 0.069778 | 0.069790 | 1.000175 | 0.9959 to 1.0038 |
| water | 0.178822 | 0.178741 | 0.999548 | 0.9907 to 1.0048 |

Capture SHA-256 prefixes follow.

| Capture | SHA-256 prefix |
| --- | --- |
| diving | `e807fcbdde3653be` |
| reef | `77ddf978c2ec74bd` |
| shallows | `3ea2b3f8ad6c3754` |
| underwater-noon | `5cf845c90414c236` |
| water | `f361c8ba3250ed65` |

## Live four-wavelength queue

This section describes the early compact stack. The
[interactive transport measurements](live-spectrum.md) also cover the
later scalar continuation queue and startup behavior.

The interactive PTX program has a special case for a single split packet. Its camera
ray is consumed once. The slot in the primary queue can then store one deferred
reflection, and three refracted siblings can share a medium, origin and random
sequence. The active mask preserves LIFO order through partial internal reflection.
This path reorders hits on traversal. The offline stack supports more general
branching and retains a separate implementation.

This experiment compared two builds at the same revision of the material code,
before adding waterfall shading. A uses the general stack and B uses the compact
queue. Run `tests/RtTime.java` with `-Dframes=275 -Dflags=1037 -Dbounces=12 -Dmode=3
-Dweather=false -Dgrid=0 -Dlook=false`, `SPECTRALGI_PROFILE=1` and
`SPECTRALGI_OPTIX_LOG=4`. DLSS Ray Reconstruction maps 853 x 533 to 2560 x 1600.
Each entry is the median GPU frame time in ms after discarding the first third.
The last column is the percent reduction between the two averages of medians.
The timers exclude loading, startup compilation and the rest of the game.

| Scene | SHA-256 prefix | A | B | B | A | Reduction |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Water | `f361c8ba3250ed65` | 70.206 | 46.983 | 46.729 | 68.489 | 32.4% |
| Coast | `0dd951cc586a1eaf` | 53.912 | 51.072 | 49.088 | 53.929 | 7.1% |
| Forest | `50cc1a521c9170b3` | 22.848 | 18.173 | 18.347 | 22.789 | 20.0% |

OptiX reported a change from 1376 to 768 bytes of live state in the spectral
program. A separate check used `tests/TransportReplay.java` with
`SPECTRALGI_READ_SAMPLE=1`. For each of four captures (wave crest, underwater,
indoor lamps and metal display), 24 frames at 256 x 160 matched exactly in the
signed, untonemapped film, including negative RGB samples. These measurements
apply to the interactive spectral program. The ordinary RGB renderer has a
different walk, and the offline film uses separate kernels.

### Offline path-tracing stack

The ordinary walk can skip a guide-training trail when it has no merge
context. The adaptive path still records that trail. OptiX reported 2368
bytes of live state before the change and 2048 after. Same build pair as
above. `PacketBench.java` with `-Dms=850 -Druns=4`, 320 x 180, guide 4,
strict transport, fixed lens. Each entry divides total GPU time by the
number of completed samples per pixel across four seeds, in ms per sample.

| Scene | A | B | B | A | Reduction |
| --- | ---: | ---: | ---: | ---: | ---: |
| Shore | 4.516 | 4.258 | 4.166 | 4.434 | 5.9% |
| Forest | 4.220 | 4.073 | 4.092 | 4.287 | 4.0% |
| Underwater | 9.628 | 9.497 | 9.292 | 9.591 | 2.2% |
| Lamps | 5.864 | 5.745 | 5.672 | 5.832 | 2.4% |
| Coast | 3.803 | 3.681 | 3.667 | 3.800 | 3.4% |

An additional check used two seeds per scene at 144 x 90 and 8 spp on all
but Forest, with a subpixel film shift. Both modes had exact guide buffers
and per-pixel counts. Color and second moment differed. The worst relative
L2 error of the signed RGB means was 9.23e-5 with mode 0 and 6.08e-5 with
mode 1 and `SPECTRALGI_CAMERA_SPLIT=2`. The largest absolute pixel component
differences were 0.01173 and 0.00491 respectively. Never treat a change of
device binaries as a bit-preserving continuation of an old film.

## Sunlight through waterfalls

A solar proposal around the refracted direction through the top of a pool can
miss the entire sunlit face of a vertical waterfall. The heaviest samples in
a CPU event trace came from paths that entered the falling sheet, scattered
on the rock and left through the front of the sheet into the solar disc.
A smaller set reflected in air or at the far side of a thin sheet and reached
the disc before any diffuse bounce.

The first change samples the refracted direction using the two-dimensional
covariance of the sheet slopes. The lateral and vertical scales have different
fall-speed dependence. The density includes a tangent plane to solid angle
Jacobian. The original BSDF still receives at least 57% of the proposals.
The second change deterministically traces both Fresnel branches when a
water reflection points into the key light or an internal reflection can see
a glint through the opposite face. This additional split applies to the
independent PT camera walk with stack space available. Each branch retains
its Fresnel throughput. Occlusion, partial whitewater coverage, the wavelength
and the actual normal are still evaluated on the traced path.

### Controlled comparison

Two sampling settings in the same prototype PTX. A was the existing guide 4.
B enabled the sheet proposal and selective splitting. No spray, no displacement,
no wind, animated sheets frozen at 10 seconds. Camera and solar direction came
from the captures. Strict path tracing with dispersion, volumes and no clamping.
Each half used 40 paired seeds at 144 x 80 and 112 spp. The second half used
40 new seeds in reverse build order. Each number below is the **mean of the
per-pixel sample variances of linear Y across seeds**, before display transforms.
The final column divides pooled B variance by pooled A variance using all 80
seeds. This measures noise at equal sample count, not accuracy against a
reference image.

| View | SHA-256 prefix | A | B | B | A | Ratio |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Sheet | `5ec67972e75205d2` | 50.26 | 2.14 | 1.71 | 84.45 | 0.0286 |
| Gorge | `e8deea8835f8572c` | 146.26 | 11.24 | 10.41 | 163.94 | 0.0698 |
| Impact | `16eea88b7080b08b` | 31.96 | 0.81 | 0.74 | 22.70 | 0.0283 |
| River | `69be1d5d7ad27781` | 23.63 | 1.50 | 10.34 | 22.63 | 0.2560 |
| Eddy | `643a848270472e79` | 43.56 | 1.80 | 1.81 | 102.45 | 0.0247 |

Each time below is the median elapsed ms per complete 112-spp iteration,
including setup and readback, after one warm iteration. Y is averaged over
all pixels and seeds. The last column divides the difference by the standard
error of the paired differences. Rare high values affect this statistic.
It cannot establish unbiasedness. River still had a peak of 1955 in one
112-spp pixel in B, versus 1956 in A.

| View | A ms | B ms | B ms | A ms | A mean Y | B mean Y | Difference / SE |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Sheet | 157.99 | 153.65 | 151.27 | 155.29 | 0.277818 | 0.281485 | 0.39 |
| Gorge | 194.93 | 196.17 | 195.99 | 192.07 | 0.187509 | 0.182291 | -0.43 |
| Impact | 187.89 | 180.32 | 182.63 | 184.68 | 0.250161 | 0.259616 | 1.52 |
| River | 169.83 | 167.16 | 167.17 | 166.94 | 0.155960 | 0.153675 | -0.50 |
| Eddy | 330.93 | 313.40 | 317.87 | 326.48 | 0.167769 | 0.163412 | -0.50 |

Use `tests/CascadeCaptureTest.java` with `-DgpuOnly=true -Dspray=false
-Dspp=112 -Dtrials=40 -Dfirst=0 -Dbins=output` on matching jars for a
repeat. Use `-Dfirst=40` and a separate output directory for the return leg.
The bins are 144 x 80 little-endian float Y. In the integrated build, guides
2 and above use the sheet proposal. Guide 4 also enables the glint split.
The prototype's diagnostic values were local to that experiment.

`tests/native/sheet_sun.cpp` checks the analytic probability density against
an independent solid-angle integral and sampler CDF on four face orientations.
The largest mass error in 256 configurations was 3.75e-7. The largest CDF
bin discrepancy in 1,048,576 samples was 0.000522.

## Spray history

At 1600 by 900, a fixed camera looked through the waterfall rim.
`RtDlss` advanced the field for 84 frames with `-Dtimestep=.025
-DendAtCapture=true -Dflags=911`. A static sequence at that last time
served as a reference for each mode. The values below are absolute
display-luma errors in 8-bit code values after matching the nearby
sky by a single median gain. Two 19 by 8 pixel ellipses centred at
(1350,320) and (1433,357) cover old silhouettes. A third at (1538,420)
covers the current drop. They share the same longitudinal axis
(0.918,0.396). The sky reference is a 150 px radius disk around
(1380,342) with x ≥ 1310 and all three ellipses removed.

| Path | Previous silhouettes before / after | Current drop before / after | Sky before / after |
| --- | ---: | ---: | ---: |
| DLSS mode 3 | 20.09 / 4.17 | 16.04 / 17.69 | 4.22 / 3.52 |
| DLSS mode 2 | 20.95 / 4.09 | 14.56 / 13.21 | 3.87 / 3.12 |
| Native resolution | 10.68 / 3.61 | 32.69 / 14.43 | 7.86 / 8.18 |

The static display history excludes moving spray. At a stationary eye
the background behind a transient drop survives until the usual depth
and normal tests can check it again. The test found an improvement in
all three old-silhouette masks. The current mode 3 drop and the native
resolution sky had slightly higher error. A static single-frame
reference cannot assess all of the temporal behavior in motion.

## Independent photo integrator

Run `IntegratorParity` with the separately compiled Prism Path example
and the renderer on the classpath. The comparison uses two independent
OptiX contexts, signed RGB and all samples. A captured water view at
96 by 54 with 24 batches of 384 spp gave the following progression.
The glint window in film coordinates was x in [0.512, 0.635], y in
(0.15, 0.33). The colour statistic is the RMS of the sample standard
deviations of R-G and B-G over the pixels.

| Example version | SD of frame Y | Colour statistic |
| --- | ---: | ---: |
| Independent walks | 0.07302 | 11.1752 |
| Split first interface | 0.02168 | 2.0582 |
| Balanced packets | 0.02392 | 0.8640 |
| Guided underwater continuation | 0.02288 | 0.3528 |

The native mean Y was 0.348421 versus 0.345405 in the guided example,
a difference of -0.003016 with paired standard error 0.006739. Outside
the glint window the relative difference was -0.040%, compared with
-1.68% before packet and guide changes. In separate 12 by 256 spp tests
with `-Dprogram=key=0` the means were 0.242868 and 0.242891. With
`-Dprogram=sky=0` they were 0.093789 and 0.093449. The latter difference
has a standard error of 0.01053. The solar comparison has limited power.

`RayQueryTest` also checks replay of the solar PDF, Fresnel and critical
interfaces, packet mass in each 1 nm bin, visibility, medium scattering
and simultaneous scenes. `HeadlessFilmTest` with `-Dprovider=prism_path:pt`
checks resume and rejection of mismatched films.

## Waterline and reflected sun

Run `tests/ManifoldParity.java` without a scene for a procedural waterline.
It looks at a strip of wall roughly 1 to 7 cm below the surface. Pass a
capture to compare a real pool. Both runs use signed linear RGB. The
4 by 3 grid starts at the lower left. Define `-Ddump=true` to write a
little-endian RGB32F array per independent batch.

The previous implementation reseeded a Newton iteration over a disc at
least 0.3 blocks wide. It solved an angular constraint in world coordinates
and removed ordinary paths inside the disc. Near the waterline, very few
starting points led to a representable solution. In a flat-water CPU
probe with a wall at x = -10, 0 of 16,384 starts converged at a 3 cm depth
and 513 converged at 5 cm. A closed-form flat solution removed the dark
line. Tightening the plane height test on its own left this capture
unchanged. It matters for adjoining levels at high world coordinates.

The implementation now solves the horizontal landing offset relative
to the receiver, using the analytic wave derivatives. Let **v** be the
upward refracted ray, **h** the depth and **s** the horizontal offset of
the surface point. The constraint is `s - h v.xz / v.y = 0`. Its Jacobian
is the identity for a flat surface, including shallow water. If **A**
is the absolute determinant of that constraint and **m** is the optical
normal, the density conversion from the source to the receiver is

```text
dOmega_air / dOmega_water = n² A dot(m, v) / dot(m, sun)
```

Radiance gains n² in the water. The value of a surface BSDF already
includes the receiver cosine. No division by another grazing cosine is
needed. The explicit strategy starts once at the plane solution. The
ordinary continuation checks whether its exit direction selects that
same root before applying the complementary power weight. Other images
of the sun and failed solves keep full continuation weight. This differs
from estimating inverse root probabilities by repeated Bernoulli trials
as in [Specular Manifold Sampling](https://iliyan.com/publications/SpecularManifolds/SpecularManifolds_Sig2020_rev3.pdf).
The split spectrum uses the active lane. A complete dispersive packet
selects one lane uniformly for the explicit connection.

`tests/native/manifold.cpp` traces the opposite direction in double
precision. The largest `abs(error)/(1+reference)` in 65,380 comparisons
was 1.21e-5, including 14,631 negative determinants. All 40,960 flat
solutions down to 2 mm and 65,536 reciprocal wave replays passed.
The procedural GPU test at 48 by 30 with `-Dflat=true -Druns=6
-Dsamples=256` gave Y 0.817169 for guided PT, 0.404986 for the original
solver and 0.817057 with the landing map. In a separate Embree test
at height 319.9 with dispersion, six batches at 96 spp gave 0.805060
and 0.806117 with standard error of the difference 0.001134.

### Captured pool

The original 2026-11-26 capture has SHA-256
`bd27b5b1ea02bc608d188ad41c8e9793ad8ac6fcae0fb816dcc1fceeabeedaa3`.
The A/B/B/A run used 96 by 60, 256 spp per batch, 24 seeds on each leg
and 24 fresh seeds on the return (`-Dfirst=24`). Each batch alternates
the order of PT and manifold. The comparison below precedes the split
of the GPU programs. A uses the original solver with solar guide 4.
B includes the landing map and the glass image-source proposal.

| Program | A | B | B | A |
| --- | ---: | ---: | ---: | ---: |
| PT median GPU ms | 239.0 | 272.5 | 272.5 | 240.0 |
| Manifold median GPU ms | 712.0 | 403.5 | 409.5 | 717.5 |
| PT mean Y | 0.972935 | 0.974554 | 0.975049 | 0.973568 |
| Manifold mean Y | 0.957251 | 0.974527 | 0.974742 | 0.948586 |

Over 48 seeds the manifold difference relative to PT changed from
-2.089% to -0.0171% (-0.85 standard errors in B). The two middle-left
cells went from -7.017% and -7.608% to -0.072% and +0.004%. In B the
largest absolute cell difference was 0.093%. The RMS pixel deviation
across seeds for the manifold walk went from 1.1612 to 0.1106, including
all bright samples. Different solar proposals also affect ordinary PT,
so use the within-build comparison when checking the solver. These
finite experiments do not establish unbiasedness for arbitrary scenes.

The next build put the two camera entry points in separate modules. A
second paired run against the original renderer gave these per-seed
medians. All 48 pairs of RGB float dumps (plain and manifold) were
byte-identical between the two corrected builds.

| GPU time (ms) | Original 1 | Split 1 | Split 2 | Original 2 |
|---|---:|---:|---:|---:|
| Plain | 248.5 | 244.0 | 244.5 | 247.5 |
| Manifold | 734.5 | 413.0 | 415.0 | 738.0 |

The live state reported for a plain trace went from 2048 bytes in
the original build and 2112 in the first correction to 2016 in the split
build. The manifold kernel still uses 2112 bytes. The two entry points
share the estimator source.

### Glass image source

A rare wall to floor path refracted out through the surface, hit glass
and reflected into the sun. In this pool at 96 by 60 with seed 28248,
pixel (9,5), zero-based sample 105, the raw Y contribution was 270,962.
A second lobe around the reflected direction plus a split at the
dielectric reduced it to 38.95. No clipping or rejection of the path
was used. Guide 4 builds two conservative 16 by 16 projection masks
for vertical glass and ice. A miss leaves the original sampling
distribution in place. The actual intersections decide visibility.

`tests/native/solar_windows.cpp` checks the normalized mixture for
no reflector, either orientation and both. In 1,048,576 samples per
case the estimates of a unit integral were 1.00112, 1.00126, 0.99980
and 1.00011. In `ReflectedSunTest` with `-Druns=12` a black awning
blocks the direct light. With the sky disabled and no glass the film
was zero. With glass, reflected light divided by direct light from the
image source was 0.095169 ± 0.000206. The Fresnel prediction at the
centre of the finite solar disc is 0.095069.

## Dedicated camera guides

`CameraGuidesTest` compares albedo, normal, motion / depth and specular
guides after the first 32 samples. The previous camera is displaced by
(+0.25, -0.04, 0) blocks and the cinema film shift is (-0.23, +0.17) pixels.
This exercises both an empty film and a second pass on a populated film.
Neither the count and seed nor either radiance moment may change on an
auxiliary pass. A traces the full paths into two scratch films. B terminates
after the primary guides. At 3840 by 2160 the two eliminated RGBA32F
buffers occupied 253.125 MiB.

These are wall times in milliseconds for just the auxiliary pass at 320
by 180. Each column is a fresh JVM. The first trial per scene is excluded
and the next five seeds give the median. All 168 comparisons passed,
including the warm-ups. The last column compares the average of the two
medians per build.

| Capture | A1 | B1 | B2 | A2 | Speedup |
|---|---:|---:|---:|---:|---:|
| Pool | 299.415 | 30.347 | 30.550 | 292.265 | 9.72x |
| Submerged | 134.358 | 7.142 | 6.125 | 129.628 | 19.90x |
| Forest | 111.106 | 3.506 | 4.302 | 107.204 | 27.96x |
| Studio | 43.300 | 2.646 | 2.629 | 44.037 | 16.56x |
| Spray | 210.337 | 15.155 | 15.865 | 211.426 | 13.60x |
| Rain | 138.473 | 7.971 | 8.742 | 142.498 | 16.81x |
| Ice | 55.270 | 2.693 | 2.702 | 55.725 | 20.57x |

The full reference paths in this particular test also exercise a different
compilation unit. Their 32-sample GPU times varied in both directions.

| Capture | A1 | B1 | B2 | A2 |
|---|---:|---:|---:|---:|
| Pool | 301.208 | 275.215 | 282.896 | 294.082 |
| Submerged | 135.813 | 126.874 | 122.649 | 130.917 |
| Forest | 109.519 | 109.023 | 111.459 | 106.393 |
| Studio | 43.498 | 46.020 | 46.675 | 45.305 |
| Spray | 217.346 | 192.374 | 186.820 | 210.836 |
| Rain | 139.141 | 130.081 | 132.506 | 139.520 |
| Ice | 55.298 | 60.452 | 58.554 | 55.536 |

### Plain walk over a longer run

`PacketBench`, 320 by 180, eight samples per launch, guide 4, four
seeds per scene after warm-up, nominal 920 ms per seed. Values are total
GPU milliseconds divided by the completed sample count, including the
last complete batch. A is the older walk before both solar changes. B
adds the new solar solver and reflected lobe in a shared kernel. C
specializes the camera modules. A process check interrupted the sequence
after B2. Both B2 and its repeat B2r are shown. A2 followed B2r.

| Scene | A1 | B1 | C1 | C2 | B2 | B2r | A2 |
|---|---:|---:|---:|---:|---:|---:|---:|
| Pool | 9.255 | 9.381 | 9.523 | 8.710 | 9.097 | 8.892 | 8.704 |
| Submerged | 4.185 | 4.143 | 3.988 | 3.815 | 3.992 | 3.978 | 3.946 |
| Forest | 3.840 | 3.305 | 3.445 | 3.368 | 3.262 | 3.322 | 3.595 |
| Studio | 1.714 | 1.334 | 1.515 | 1.460 | 1.300 | 1.304 | 1.537 |
| Coast | 3.644 | 3.404 | 3.396 | 3.321 | 3.314 | 3.316 | 3.415 |
| Ice | 2.313 | 1.832 | 1.866 | 1.828 | 1.691 | 1.705 | 1.947 |
| Spray | 6.397 | 6.967 | 5.910 | 5.886 | 6.460 | 6.464 | 5.934 |

The pool varies more between orders than between A and C. The shared
kernel wins on the studio, forest and ice scenes when compared with C.
Splitting helps with the spray and submerged scenes, avoids compiling
the full solver for a plain camera and allows short auxiliary passes.
These numbers predate the new rain dispersion path.

## Scattering by rain

The [generator](../tools/spectrum/README.md) resolves the 12–76 degree interval around the
antisolar direction. For the drop-size convergence check the reference used 4096 equally spaced
diameters at seven wavelengths from 425 to 725 nm, in steps of 50 nm. The relative L2 errors over
the three rain profiles and sampled angles were 0.002775 for 480 uniform samples, 0.001533 for
480 nonuniform samples and 0.001101 for 1024 nonuniform samples. The quadratic spacing puts more
samples toward the small drops and varies the step between resonances. Reconstructing the stored
low-rank tables gave 0.001228 against that reference.

A second reference used 2048 uniform diameters at 19 interstitial wavelengths from 362.5 to 812.5 nm.
Linear interpolation of the decoded 5 nm table gave relative L2 of 0.003220 over 36,537 values.
The median pointwise relative error was 0.073%, the 95th percentile 0.441%, the worst 6.20%.
67 values exceeded 2%. Cubic filtering brought the L2 error to 0.003072. The small gain did not
justify extra taps. Both comparisons hold the spherical drop model fixed.

| Wavelength | Primary radius | Secondary radius |
|---|---:|---:|
| 450 nm | 40.90° | 53.00° |
| 550 nm | 41.50° | 51.85° |
| 650 nm | 41.95° | 51.10° |

With the measured solar spectrum, `RainbowTest` observes a green contribution of 0.00076278
through four metres and 0.00229464 through twelve metres. A roof reduced the latter to zero.
A 2 nm midpoint grid can skip narrow solar lines. We now stagger the 1 nm integration across
pixels. A separate 0.025 nm run gave RGB (0.115972, 0.195857, 0.319058) with the bow, compared
with (0.115968, 0.195864, 0.319057) from the staggered integral. Path tracing gave
(0.115973, 0.195863, 0.319084), Embree gave (0.115961, 0.195875, 0.319054) and live spectrum
gave (0.115964, 0.195877, 0.319055). These are linear film values before reconstruction or grading.
The table models one scattering event in a population of spherical drops. Angular trends and the
screen-space shelter test do not validate a full storm simulation.

## Rough interfaces

The [boundary test](../tests/native/rough_boundary.cpp) compares the first collision against
independent angular quadrature and checks a cosine bath on both sides. The grid includes grazing
incidence down to cosine 0.000001 and relative indices from 1.00001 to 4. The former constant survival
probability of 0.875 every eight collisions after order 16 produced an energy error as high as 0.110257
at the fixed sample count. Rare long walks received very large weights. The shipped tail uses
polynomial survival and delays roulette in that regime. In 28,311,552 trials the maximum order reached
1090. The worst observed loss rounded to 0.00000000, the first-order discrepancy was 0.0009774 and
the quadrature refinement changed the reference by 0.0001673. The binned reciprocity residual was
0.001090 and the weighted transmission imbalance 0.001314. These are finite-sample checks.

`RoughGlassTest` sends 32,768 probes through a glass–ice contact. 583 reflected and 2,184 had multiple
facet encounters. Average continued energy was 1.000000. With a small emitter, green radiance fell
from 1.000029 without the pane to 0.917989 with clear glass and 0.173772 with a rough interface.
A larger emitter behind the same rough pane produced 0.846996. A pure attenuation or image blur would
miss this change in angular support. With dispersion enabled the small-emitter sample gave 0.175167
for PT, 0.173270 for Embree, 0.174995 for live spectral and 0.174425 for BDPT. The glass walk is a
sampled interface with internal random variables. A facet's PDF is insufficient to connect an arbitrary
direction there. See [ray queries](ray-queries.md) for the extension contract.

## Sunlight through glass and ice

For a camera vertex inside a block, [solar.cuh](../native/live/solar.cuh) samples the
air-side solar disc and a candidate exit face. A shadow walk verifies the interface.
The change of solid angle from air to the solid is `cos_air / (n² cos_solid)`. The n²
factor in radiance transport cancels it, and the axis probability is proportional to
`cos_air`. Using the air-side density inside the block would change both irradiance
and the balance against BSDF sampling.

The interactive solar photon map stores flux and a direction selected in proportion to
incoming flux per channel. A photon competes with priority `flux / Exp(1)`. Colour channels
can share the draw. Neighbouring cells have independent draws so that multiplying the
maximum by a reconstruction weight also samples the mixture of cells. The BSDF uses
the selected direction and divides out the geometric incidence cosine already present
in the flux. Sharp specular lobes keep their own sampling strategy. The map still has
finite spatial bandwidth, a fixed capacity and a bounded footprint. Reference mode
does not use it.

At high sun near water, [the launch grid](../native/live/photon_launch.cuh)
assigns more of its strata to a 10 × 10 block square near the eye. Each
sample carries the area of its own cell times the projected irradiance.
All strata still tile the same 36 × 36 horizontal footprint. Integer
rounding of a shoulder cannot change total flux in uniform illumination.
The reconstruction filter, storage grid, wavelength paths and ray count
are unchanged. Low sun, a high viewpoint, a dry surface index or a grid
under 128 cells per axis restore uniform spacing. The higher density
trades samples in the outer regions for steadier nearby highlights.

- [photon_launch.cpp](../tests/native/photon_launch.cpp) checks area,
  first and second moments, seams, off-centre foci, camera height, mixed
  water levels, small grids and the low-sun transition.
- [directional_light.cpp](../tests/native/directional_light.cpp) checks angular encoding,
  reconstruction and 1,048,576 reservoir trials, then samples 576,000 exit directions.
- [SolidSunTest](../tests/SolidSunTest.java) compares camera and photon illumination from
  five face orientations through two materials. The largest relative difference among the
  30 channels was 0.467%.
- [PrismEnergyTest](../tests/PrismEnergyTest.java) integrates the projected aperture and
  the rough-floor BSDF. The 192-frame ratios of measured to predicted energy were
  0.999582, 1.001976 and 1.004002. A separate 768-frame run on this prism reduced the
  largest inferred single-frame value from 6,104 to 3.02. Four values exceeded 20 in
  the original stream and none in the revised one. This is a stress case for an
  unmatched glossy path to the sun. No film clamp is used in this comparison.

### Glass seen from either side in the spectral walk

The live wavelength walk and the offline walk use a different strategy from
the RGB connection above. [glass_guide.cuh](../native/glass_guide.cuh)
changes the continuation distribution. It traces the complete path through
panes and media, with the usual Fresnel decisions, attenuation and blocking.
The ordinary BSDF or phase sampler remains in the mixture.

* In air, project the smooth panes along the light and the three reflected
  directions. The four 16 by 16 masks select possible images at a vertex.
  Parallel refraction moves a beam without changing its final direction.
  A separate, wider image targets water reflecting light onto nearby walls.
  The wave height grid just estimates where the reflection could occur.
  Overlapping images contribute **all** their densities.
* Inside glass and ice, draw an exterior direction `s` and choose an exit axis
  `i` with probability `s[i]²`. The sum of these probabilities is one.
  The density pushed through Snell's law includes `n² |wi[i]| / |s[i]|`.
  Multiplying gives `n² |wi[i]| |s[i]|`, continuous down to zero on each
  critical circle. Sum every valid inverse. The probability of continuing
  with this proposal is 0.32. The sampled direction never forces a boundary.
* In `q = (1 - cos θ) / (1 - cos θ_light)` the kernel is constant to the rim,
  then proportional to `(1 + (q-1)/0.05)⁻²`. Normalise over the finite sphere.
  This avoids a hard edge in the PDF when rotating narrow cones through a
  frame or recovering a direction from glass. The actual emitter still has
  its original radius, spectrum and energy.
* A saved projection or a dry water column can waste samples. Neither can add
  radiance on its own. `SPECTRALGI_GLASS_GUIDE=0` disables the window proposals.
  The water proposal has its own control. [RayBatch.SOLAR](ray-queries.md)
  reports the corresponding density for both sampled and supplied directions.

[WindowSunTest](../tests/WindowSunTest.java) compares the film to the closed
form for parallel tinted glass including internal reflections. It also
illuminates a tiny diffuse patch in contact with the glass. The receiver and
host have matched indices. At exterior cosines 0.31 and 0.92 the predicted
ratio is the ratio of the cosines times Fresnel transmission and Beer survival.
All three walks used 256 spp. GPU PT pooled four seeds.

| Measurement | Analytic | GPU PT | CPU PT | Spectral live |
| --- | ---: | ---: | ---: | ---: |
| Slab transmission | 0.630235 | 0.629060 | 0.628536 | 0.629532 |
| Reflected image | 0.067330 | 0.067214 | 0.066921 | 0.066204 |
| Blocked image | 0 | 0 | 0 | 0 |
| Contact ratio | 0.262678 | 0.262526 | 0.264327 | 0.262576 |

[solar_windows.cpp](../tests/native/solar_windows.cpp) checks disc images,
normalisation and projected flux. Of 20,971,520 additional grazing samples
over five indices, 75 had zero density with the previous axis weight
`|s[i]|` and none did with the squared cosine. Renormalising the vector a
second time still changed 48 densities by more than 2%. [RayQueryTest](../tests/RayQueryTest.java)
replays the original float directions. The error between the sampled and
evaluated proposal was below 1e-6 in both the glass and water batches.

## Film support and colour input

The film origin moves with the per-frame jitter. The camera, MLT primary samples,
light-tracing connections and reconnection now use [one film](../native/transport/film.cuh).
All return physical sensor coordinates. Subtract the frame shift only when finding
the array pixels that a splat reaches. Returning an out-of-bounds box sample to the
nearest edge had over-exposed the leading edge and under-exposed the other one.
Projection uses both focal lengths, including when the gate aspect differs from `W/H`.

For a Gaussian with σ = R/2 truncated to the disk of radius R, the radial CDF is
`(1 - exp(-2 r²/R²)) / (1 - exp(-2))`. Inverting it consumes two primary samples
irrespective of radius and gives the same density used by splats. The path through
a Gaussian-filtered pixel can change for a fixed seed because rejection draws are gone.

- [film.cpp](../tests/native/film.cpp) integrates the filter over the corner pixel,
  checks the second moment over 1,048,576 samples per radius, and compares directional
  densities against solid angles of rectangles. For R = 0.5, 0.51, 1.25 and 2.5 the absolute
  corner error was at most 0.000017. Three gate aspect ratios were tested.
- [FilmEdgeTest](../tests/FilmEdgeTest.java) measures a uniform emitter in 32 × 24 pixels
  with 24 rounds of 131,072 MLT proposals, all large steps. It samples *all* four
  borders, excluded by the older image alignment check. The reference PT border
  errors were below 0.020%. Each number below divides a strip mean by the interior mean.

| Filter | Shift in pixels | Old left / right / bottom / top | New left / right / bottom / top |
| --- | --- | --- | --- |
| Box | −0.4375, +0.375 | 0.5556 / 1.4304 / 1.3725 / 0.6228 | 0.9909 / 0.9936 / 0.9996 / 0.9983 |
| Box | +0.4375, −0.375 | 1.4289 / 0.5606 / 0.6248 / 1.3725 | 0.9909 / 0.9936 / 0.9996 / 0.9983 |
| Gaussian R = 1.25 | −1, +1 | 0.9112 / 0.9971 / 1.0018 / 0.9184 | 1.0037 / 0.9997 / 0.9997 / 1.0009 |
| Gaussian R = 1.25 | +1, −1 | 0.9991 / 0.9121 / 0.9184 / 0.9996 | 1.0037 / 0.9997 / 0.9997 / 1.0009 |

Uniform illumination and identical primary streams make agreement across opposite
shifts expected after correction. This checks support, separate from convergence
on scenes with difficult light paths.

Textures, emitter power estimates, water tint and fog inversion use the
[piecewise sRGB transfer](https://www.w3.org/TR/css-color-4/#predefined-sRGB).
The earlier cubic underestimated linear light at 8/255 by 55.8%. CPU evaluation
of every 8-bit texel × tint pair differed by at most 2.20 × 10⁻⁷ from double
precision. On the GPU, [RayQueryTest](../tests/RayQueryTest.java) measures a
256-level texture ramp through the extension API (max 3.75 × 10⁻⁷). Its independent
Fresnel/alpha test covers one to three thin filters, clear space, opaque stops and
glass at two wavelengths. Single-filter throughput was 0.571178 with the cubic
versus an analytic 0.570713. The revised values pass a 10⁻⁵ tolerance.

## Bidirectional shadow work and vertex storage

Fixed-seed [PacketBench](../tests/PacketBench.java) on the RTX 5060 Laptop GPU at
320 × 180. Each row shows milliseconds per iteration, excluding setup, JIT and
readback. Captures are the shallow shore, forest and coast. These are isolated
experiments before the new colour transfer and film changes. Do not multiply
their speedups or extrapolate them to a different scene.

Straight shadow walks fetch the material word first. Only a thin colour filter
needs a texture lookup. Local and infinite sources share a shadow call at each
direct-light site. PPM surface probes skip the unreachable volume path.
The measured BDPT continuation changed from 4,832 to 4,448 bytes. Four independent
runs of 12 iterations per capture, in execution order (the app updated between
the two halves):

| BDPT variant | Shallows | Forest | Coast |
| --- | ---: | ---: | ---: |
| Original | 34.65 | 35.32 | 32.41 |
| Specialised shadows | 28.32 | 26.98 | 27.50 |
| Also outline spectral BSDF | 30.35 | 29.99 | 29.41 |
| Outline surface decode instead | 30.21 | 29.04 | 28.98 |
| Outline surface decode instead | 28.89 | 28.67 | 29.27 |
| Also outline spectral BSDF | 33.61 | 34.99 | 32.62 |
| Specialised shadows | 28.65 | 27.33 | 28.26 |
| Original | 34.11 | 35.42 | 34.42 |

The two retained shadow runs matched the original mean luminances to six
decimals (0.092969, 0.221683, 0.226087). The surface decode experiment shifted
the coast to 0.226111. Both extra outlining experiments were discarded.

VCM now retains 16 indices into its immutable light pass. The camera and
adaptive bidirectional continuations fell from 4,224 to 1,984 bytes in this
comparison. Both builds used specialised shadows. Each entry uses 4 × 11
iterations. A busy-process check interrupted the reverse pair, which was
restarted in full.

| VCM storage | Shallows | Forest | Coast |
| --- | ---: | ---: | ---: |
| Vertex copies | 23.03 | 25.36 | 19.74 |
| Indices | 17.22 | 17.82 | 13.73 |
| Indices, interrupted pair | 14.92 | 16.61 | 12.97 |
| Indices, restart | 14.99 | 17.10 | 13.45 |
| Vertex copies | 20.82 | 22.50 | 19.34 |

All five luminance triples were (0.096969, 0.221633, 0.231887).
[The host probe](../tests/native/probe.cpp) now changes the reservoir salt on every
trial. With 40 inputs, 16 slots and 20,000 trials the two stores agreed on every
selected item, estimated/full sum was 1.00020 and the largest relative deviation
of any marginal inclusion probability was 2.238%.

Ordinary BDPT lacks this pre-existing array. A 128 × 128 scratch-tile experiment
reduced continuation size from 4,448 to 1,920 bytes but consistently lost in
the forest. The copy to external storage and smaller tiles were both discarded.
Each run below uses 5 × 16 iterations with both variants at the same tile size.

| BDPT storage | Shallows | Forest | Coast |
| --- | ---: | ---: | ---: |
| Local | 34.09 | 40.60 | 34.60 |
| Scratch | 32.72 | 42.82 | 36.41 |
| Scratch | 31.83 | 42.05 | 32.27 |
| Local | 33.79 | 39.39 | 33.57 |

## Metropolis light transport storage

The GPU uses one shared spectral evaluation routine for the mutation kernel.
The proposed camera sample has a dedicated slot. Its light path writes
straight into the remaining 31 slots, with the same reservoir correction
as before. Accepting a state copies only occupied slots. The GPU stores
the 16 retained light vertices per chain in an array indexed by launch
position. This memory can be shared with the photon map. Successive
bootstrap launches use the same space and 8,192 independent chains fit in
one launch. CPU proposals use the same layout with local vertex storage.

The following isolated comparison predates the layered diffuse model.
[PacketBench](../tests/PacketBench.java), mode 6, four runs of five
iterations per scene at 320 × 180, 8,192 chains × 16 mutations. Each
entry is milliseconds per iteration after bootstrap and warm-up.
The prototype allocated room for 16,384 temporary paths so it could
also serve the larger bootstrap launches. The last optimization was
discarded because a second global list bought little extra speed.

| Change, cumulative | Shallows | Forest | Coast |
| --- | ---: | ---: | ---: |
| Original | 141.38 | 147.51 | 115.92 |
| Share BSDF function | 132.31 | 131.25 | 104.24 |
| Store light splats once | 130.41 | 126.48 | 102.65 |
| Shared vertex storage | 128.53 | 123.70 | 99.95 |
| Global proposal list | 127.28 | 123.25 | 99.18 |
| Global proposal list | 127.22 | 122.91 | 98.87 |
| Shared vertex storage | 127.20 | 123.22 | 99.23 |
| Store light splats once | 128.42 | 124.75 | 100.66 |
| Share BSDF function | 130.34 | 129.73 | 102.92 |
| Original | 141.46 | 147.15 | 115.60 |

The three luminance means were 0.093250, 0.221656 and 0.226672 in
each run. Per-ray live state on this GPU fell from 6,144 to 3,392
bytes for the selected combination. The improvement from sharing the
BSDF is specific to the mutation kernel. It slowed the BDPT comparison
above. Timings exclude the first driver compilation, which can still
take minutes on this GPU.

## Photon storage and replay

A photon pass creates links only for the strategies present in that
iteration. The caustic-only pass has no general surface hash or
per-path lists. A general pass starts at two vertices per light path.
If the map fills, the counter continues, the host grows the storage,
clears the partial image and retries the same seeds. The retry skips
guide training. Exceeding the retry or address limits fails the job.
`photon_map_replays` in a photograph's manifest counts retries,
independently of local reservoir subsampling.

[PhotonStorageTest](../tests/PhotonStorageTest.java) uses an enclosed
room with a bright ceiling panel. The first pass stored 6,144 of 23,112
vertices from 3,072 paths. It replayed with 28,890 slots and reused the
allocation for the rest of the 128 iterations. Accounted photon
storage grew from 1,011,716 to 4,665,716 bytes. The VCM mean was
0.4073810 versus 0.4071231 for 384 path samples per pixel. Switching
back to path tracing reproduced 0.4071231 even without an explicit
film reset. This is a regression check on pass ownership and finite
memory. It puts no bound on finite-radius merging bias.

## Section acceleration structures

[geometry.cpp](../native/geometry.cpp) builds one OptiX geometry
acceleration structure (GAS) per terrain section. It asks for the
compacted size on static builds of at least 128 quads. A batch returns
up to 96 sizes together. The camera polls the three pending buffers,
skipping compaction when the queue is full. Photo setup waits to build
its instance structure until sizes are available. A build number ties
each result to a specific section, including its full or dry variant.
Unloading a section and reusing its coordinates cannot replace a newer
handle. The renderer keeps the uncompressed structure when a compact
allocation fails or would save less than 4 KiB. Entities, strikes,
moving water and spray keep their normal update paths.
See the [OptiX acceleration structure guide](https://raytracing-docs.nvidia.com/optix8/guide/optix_guide.241022.LTR.pdf#page=39).

Set `SPECTRALGI_GAS_LOG=1` to report resident section buffers in bytes
and cumulative compaction counts. Set `SPECTRALGI_GAS_COMPACT=0` to
disable this step. `GeometryLifetimeTest` replaces sections in flight,
checks 29,952 surface queries, rebases, resets, and compares two frames
after replacing live sections. `WaterGeometryTest` exercises dry copies.

[PacketBench](../tests/PacketBench.java) used `-Duploads=5 -Dchecksum=true
-Dspp=16 -Druns=3` with the same five captures in each process. A is
disabled, B enabled. Setup lists the median wall time of five warm scene
uploads through the first GPU fence. Render lists mean GPU time for 16
samples per pixel at 320 × 180. Section GAS excludes quads, instances,
staging, build scratch and free pool space. A change in that column
does not imply the same change in the application's total VRAM.

| Scene | Sections | GAS A / B, MiB | Setup A B B A, ms | Render A B B A, ms |
| --- | ---: | ---: | --- | --- |
| High coast | 709 | 47.708 / 14.434 | 143.51 155.53 153.68 142.99 | 43.68 43.11 43.61 43.93 |
| Forest | 316 | 44.920 / 11.118 | 97.92 104.20 98.69 96.15 | 52.29 52.42 53.13 53.01 |
| Shallows | 1,320 | 104.561 / 28.852 | 320.80 341.81 331.64 320.57 | 91.75 93.01 92.64 92.64 |
| Coast | 337 | 34.911 / 9.736 | 103.40 114.58 113.34 106.84 | 58.22 58.43 58.13 58.03 |
| Rain walk | 753 | 94.472 / 23.039 | 201.34 216.55 214.18 201.89 | 77.93 78.28 78.10 77.84 |

Each of the six raw films matched byte for byte for every scene and
seed. The gain was memory, with an extra 2.5–21.0 ms on setup. An
alternative using `PREFER_FAST_BUILD` increased the compacted shallows
GAS from 28.85 to 58.33 MiB. That build and the one with neither
preference flag both changed fixed-seed results. We retained
`PREFER_FAST_TRACE`. A different traversal order can change the choice
between coincident triangles.

The DLSS regression used `RtDlss` with 1,600 × 900 output, 533 × 300
input, flags 911, mode 3, 160 frames and 36 measured frames. Temporal
green differences were 0.063, 0.122 and 0.147 for the high coast, forest
and rain walk respectively in all four runs. The first and last scenes
produced identical PNGs each time. Forest exposure was 0.69874, 0.69874,
0.69874 and 0.69871. The high coast capture here predates the fitted
horizon. Its purpose is checking repeatability.

## Rough diffuse reflection in motion

For this test A disables rough diffuse and B enables it. Use
[`RtDlss`](testing.md#camera-motion) with `-DroughDiffuse=0` or `1`.
DLSS mode 3, 533 × 300 to 1600 × 900, flags 911, grid 320, look on,
160 frames including a 7.2 degree turn over the last 36. Each result
averages about 12.9 million green samples after reprojection. The last
column is mean 8-bit luma of the last frame from `ImageDiff`.

| Scene | Aligned MAD A B B A | Aligned RMS A B B A | Luma A B B A |
| --- | --- | --- | --- |
| Forest | 0.7621 0.7616 0.7622 0.7610 | 1.6975 1.6950 1.6978 1.6947 | 81.80 82.51 82.51 81.78 |
| Coast | 0.6830 0.6788 0.6788 0.6830 | 1.1395 1.1242 1.1242 1.1395 | 105.91 105.94 105.94 105.91 |
| Rain walk | 1.0384 1.0435 1.0435 1.0384 | 2.0507 2.0627 2.0627 2.0507 | 60.88 61.14 61.14 60.88 |
| Shallows | 1.1477 1.1758 1.1763 1.1445 | 1.9806 2.1558 2.1306 1.9420 | 90.73 90.96 90.96 90.73 |

The largest increase in RMS was in the shallows. With a stationary camera, green
MAD there was 0.207 0.214 0.216 0.207. Shading and exposure changed in both tests.
View these as end-to-end results. The [furnace and directional checks](materials.md)
isolate the scattering function.

## Keeping the wavelength packet in registers

These runs isolate a change to the continuous-spectrum camera before the
glass proposal below. A includes the tabulated observer, measured pigments,
the rough dielectric substrate and finite-segment atmosphere. B passes
wavelengths by value at shared call boundaries, returns a wave footprint
instead of taking the address of a member of the surface, and stores a
water absorption table in read-only device memory. The interactive packet
walk expands a few additional optical routines. The offline families keep
those routines out of line to limit duplication. Neither version drops a
wavelength, reduces depth or clamps a path.

The important effect of a reference parameter here is what NVRTC has to
keep addressable. Merely passing a wavelength packet by value to four
groups of functions cut local storage in the camera entry from 624 to
304 bytes in the diagnostic PTX. In a separate single-scene screen this
took an interactive garden frame from 93.79 to 56.79 ms. The production
change took OptiX live state from 1152 to 608 bytes for the spectral
camera and from 2240 to 1888 for the independent offline walk.

On an RTX 5060 Laptop, run `RtTime` in fresh processes with
`-Dframes=220 -Dflags=1039 -Dbounces=12 -Dlook=true -Dgrid=320 -Dmode=2 -Dwidth=1600 -Dheight=900`.
The input to Ray Reconstruction was 1067 by 600. These are renderer GPU
medians with the scene's weather state and advancing time. No game
tick, shader compilation or terrain upload is included. The photographic
measurements use `PacketBench` at 320 by 180, mode 0, four repetitions at
64 samples per pixel, with `-Dchecksum=true`, including the same fractional
film shift in each run. Offline columns are milliseconds per sample per
pixel for the whole frame. In each column the order is A, B, B, A.

| Capture | Live GPU ms | Offline GPU ms |
| --- | --- | --- |
| Greenhouse | 92.439 46.489 46.818 90.380 | 9.68 8.22 8.29 10.09 |
| Shallows | 135.814 70.860 70.812 139.041 | 6.84 5.72 5.46 6.89 |
| Forest | 26.464 17.152 17.278 26.194 | 3.89 3.49 3.58 3.84 |
| Rain walk | 117.095 59.210 59.125 118.484 | 5.93 4.84 4.58 5.82 |

The 16 raw offline films preserved all four auxiliary buffers exactly.
The largest relative L2 differences for accumulated radiance and second
moment were 3.91e-7 and 5.69e-6 respectively, both in shallow water.
For the live candidate, `TransportReplay` at 256 by 160, 24 frames, flags
1061 compared signed samples in these four scenes plus underwater and
greenhouse flowers. The largest relative RMS was 8.78e-8. An alternative
that passed the full key light by value was faster in some views but
changed the shallow-water replay by 0.72%. We left that change out.

Interactive timings refer to the continuous-spectrum camera. The
default RGB walk has different costs and a separate performance budget.

## Tiled bidirectional light and camera passes

The earlier 128 by 128 experiment in [vertex storage](#bidirectional-shadow-work-and-vertex-storage)
kept the two walks in one ray generation program. In the current
[BDPT kernel](../native/offline.cu) a separate light program writes the path
as stripes of 16-byte words across neighbouring threads. The camera program
recovers the wavelength packet from the pixel key and continues from the
saved random state after the light path. This keeps the pairing of paths,
thin-lens sample, filter sample, overflow reservoir and splats intact.

[The host](../native/offline_render.cpp) reuses the photon arena and tries
a 256 by 256 tile, halving the side on allocation failure down to 32. The
last partial rows and columns use the dimensions of the actual launch.
In this comparison the old OptiX program kept 4,544 bytes live across
a trace. The light and camera programs now carry 832 and 1,312 bytes.

The table gives GPU milliseconds per full-frame sample on the RTX 5060
Laptop. Each cell shows both pairs in execution order, original, split,
split, original, in separate processes. Four repetitions of 12 samples
at 320 by 180 and four of eight at 960 by 540. The smaller run saves
the linear films. The larger uses summary statistics only.

| Capture | 320 by 180 | 960 by 540 |
| --- | --- | --- |
| Shallows | 31.19 15.62 15.21 31.57 | 242.44 124.31 116.98 257.69 |
| Forest | 31.12 15.13 15.02 31.54 | 243.69 119.61 125.41 244.34 |
| Coast | 30.60 13.80 14.25 30.78 | 251.83 100.04 108.66 253.03 |
| Greenhouse | 38.50 19.84 19.56 39.62 | 311.71 151.61 157.74 324.42 |

The largest relative L2 difference of the short linear films was 5.78e-8
with identical sample weights. At the larger resolution the mean Y
matched at six decimal places in each case. Floating-point accumulation
order can change when the light and camera splats run separately.

The offline startup path also has a small preparation program. The
full interactive walk is unnecessary for the environment, distributions
and geometry needed by a headless renderer. In a separate cold-cache
test of the workshop (640 by 360, path tracing, 16 samples, seed 13583,
look enabled, no denoising), starting the JVM through writing the files
took 44.16, 19.87, 20.00, 41.94 seconds. Each launch had an independent
empty OptiX cache. These figures include startup and output. They do
not measure steady-state throughput.

## Surviving a collision on the way to the solar disc

Guiding the angle of a path towards a refracted sun makes its sampling
density high. A low throughput on that ray can be appropriate, since the
disc occupies very little solid angle. The usual product of throughput
and scattering can nevertheless be large after a forward collision in
the water. Russian roulette based only on throughput made a tiny subset
of these paths carry almost all their class's weight. Compensating the
density at the current bounce helped BDPT for direct exits but missed
collisions on the connecting segment.

With an active solar proposal, the PT and bidirectional camera walks
use at least 0.85 survival for a nonzero water-volume continuation at a
roulette vertex. A custom `roulette` stage can still make its own choice.
The actual continuation probability still divides the surviving weight,
with the usual stochastic rounding for split PT. There is no radiance
cap, change to the phase function, or extra depth limit. This bounds the
single roulette multiplier to about 1.18 under the default policy. A
second run with a minimum of 0.25 left substantially higher variance.
An alternative that carried a previous density ratio in the ray state
cost more and left more outliers across successive collisions.

[WaterRouletteTest](../tests/WaterRouletteTest.java) isolates a six metre
water column over a diffuse floor. Its 12 independent 64-sample PT films
gave the following mean luminance and squared coefficient of variation
over all pixel/trial pairs. A 384-frame live run (3,538,944 raw samples)
checks a separate program and random sequence.

| Start of roulette | Earlier mean | Current mean | Earlier CV^2 | Current CV^2 |
| --- | ---: | ---: | ---: | ---: |
| 2 | 1.157733 | 1.163401 | 1.16676 | 0.12549 |
| 3 | 1.162396 | 1.163276 | 0.21415 | 0.11516 |
| 8 | 1.163064 | 1.163068 | 0.11233 | 0.11233 |
| Live, 3 | 1.163800 | 1.163166 | 15.1832 | 6.8423 |

In a second check, the scenes were vanilla captures with moving-water
geometry at a fixed time. Each cell gives the two pairs in order,
earlier, current, current, earlier. [PacketBench](../tests/PacketBench.java)
`-Dmoments=true` reports sample variance across independent seeds per
pixel, averaged in linear light without a per-pixel denominator. The two
pairs use distinct seeds. PT used 18 films of 48 samples, then 32 of 64.
BDPT used 12 films of 24 samples in both pairs. GPU time is in milliseconds
per full-frame sample at 192 by 108 on the RTX 5060 Laptop.

| Estimator and capture | Luminance variance | GPU ms |
| --- | --- | --- |
| PT, diving | 0.02172 0.00548 0.00416 0.02272 | 5.855 5.875 5.971 5.732 |
| PT, shallows | 0.01326 0.00926 0.00638 0.22249 | 3.104 3.089 3.168 3.109 |
| PT, kelp | 0.00771 0.00344 0.00418 0.07643 | 6.240 6.141 6.219 6.224 |
| BDPT, diving | 0.12748 0.01756 0.01819 0.12076 | 11.337 11.635 11.525 11.179 |
| BDPT, shallows | 0.07125 0.02664 0.02367 0.17911 | 9.807 10.047 9.864 9.644 |
| BDPT, kelp | 0.08461 0.01055 0.01006 0.15631 | 11.090 11.343 11.200 10.900 |

The large changes between earlier runs show why a single brightest pixel
or a single seed is a poor ranking criterion. The simple pool controls
mean preservation independently. One particularly large 64-sample
shallows value still reached 11.26 on the revised branch.

The interactive mesh regression now has two controls. A flat surface gives
the same rays under guide 2 and 5. With displacement, the interactive PTX
previously produced **zero** differences in 552,960 green samples. Copying
the launch aggregate and testing its table directly restored agreement
with the intended selection. [SolarMeshTest](../tests/SolarMeshTest.java)
then found 414,997 changed values above 1e-6 with a total ratio 0.999966.
This tests proposal selection. The mesh-aware option remains independently
switchable.

## Height fog and the last segment of a path

[Height fog](../native/transport/height_fog.cuh) splits a segment at the base
plane. Below the base the density is constant. Above it the integral over
length L is ρ₀ L (1 − exp(−q)) / q, where q is the vertical rise divided by
the scale height. The horizontal limit is ρ₀ L. A downward segment has a
negative q. Free flight inverts this same integral. Shadow transmittance
and the competing distance densities use it directly. The upper boundary
remains 9.2 scale heights above the base.

In [HeightFogTest](../tests/HeightFogTest.java), each of twelve beams has
32,768 independent samples. The largest RMS error of **one visibility
sample** against analytic transmission went from 0.4994 with tracking to
3.45e-7. The largest absolute CDF error at the four collision checkpoints
was 0.00182. This measures the variance of a segment in an isolated fog
layer. Other media, occlusion and path directions still contribute noise.

[TerminalSegmentTest](../tests/TerminalSegmentTest.java) checks the
depth-limited camera walk and the strict walk separately. At a depth
limit the last connection may cross thin straight filters, see an emitter
or escape. An extra volume collision, reflection or refraction would spend
another scattering event. In the light-only diagnostic, adding the
equiangular camera estimator as well would count some paths twice.

| Test | Before | With the boundary fixes | Analytic target |
| --- | ---: | ---: | ---: |
| Single scattering | 0.999711 | 0.425410 | 0.425785 |
| Strict white furnace | 0.999711 | 0.999711 | 1.000012 |
| Two filters, continuation | 0.000018 | 0.751368 | 0.752342 |
| Two filters, MIS | 0.100739 | 0.751417 | 0.752342 |

The finite-lamp test compares against an independent phase-only estimate.
The light-only / phase-only ratio went from 1.39267 to 1.00702. The
three-way MIS ratio was 1.00509 after the fix. Ratios allow the two runs
to use different lamp intensity settings.

## Internal reflections of the solar disc

In a rectangular glass rib, total internal reflection can reverse a
direction component many times. There are at most eight sign patterns.
The previous exit proposal could see the directly refracted sun and
assign almost no density to a bright image reflected in a side wall.
On two individual aquarium paths, the maximum absolute linear RGB
contribution was 244,156 and 267,443. Replaying the same camera samples
with a proposal that includes the reflected images gave 21.39 and 22.37.
These two samples diagnose a long tail. They do not establish the mean.

The [glass guide](../native/glass_guide.cuh) reserves half the proposal for
the direct image. The other half samples sign changes along the available
wall axes. A one-sided axis-aligned receiver folds the corresponding sign
into its hemisphere. The PDF sums the two preimages of that fold, including
all overlaps near a symmetry plane. The Snell Jacobian still applies at
each possible exit, and the actual path samples the Fresnel and visibility
events. No threshold is applied to the sample value.

[InternalSunTest](../tests/InternalSunTest.java) compares a planar receiver
to the same receiver behind one or two perpendicular pairs of side walls.
The walls end at the top of the rib. Black stops outside the sides isolate
the light entering through the top. Unfolding the specular path preserves
distance through the solid, the transmission factor and the projected
solid angle. At 48 × 32 and 512 samples per pixel, the largest channel
difference was 0.89% across glass and ice. Relative variance of green on
the folded paths went from 88,000–264,000 to 15.36–32.74. The planar
controls remained at 3.20 and 3.10. The independent sign enumeration in
[solar_windows.cpp](../tests/native/solar_windows.cpp) had a maximum
relative density discrepancy of 3.4e-7.

## Sampling the sky at the poles

[environment.cuh](../native/environment.cuh) integrates the sky over a
128 × 64 latitude–longitude grid. Every cell receives at least one of
the 2²⁴ equally likely values of the random number generator. The
remaining values are allocated by integrated luminance. The sample and
hit densities use the same integer interval divided by the solid angle
of the cell. Within a cell, azimuth and the cosine of the polar angle
are uniform. A small inset at a bin boundary keeps roundoff below a bin
crossing. The azimuth inset is at most 0.75 microradians. A hit
uses both the transverse radius and the vertical component to recover
the polar angle. A vertical component rounded to one can still have
a meaningful azimuth.

[SkySamplingTest](../tests/SkySamplingTest.java) generates 524,288
direct lighting proposals per environment on the GPU and queries their
hit densities with escaping rays. The table reports samples that failed
to return sky and relative PDF disagreements above 0.001, respectively.
The two caps occupy four HDR image rows each, at 4,096 times the
background. Checkerboard contrast is one million to one.

| Environment | Before, missed / mismatched | After, missed / mismatched |
| --- | ---: | ---: |
| Constant | 4 / 76 | 0 / 0 |
| North | 765 / 41,756 | 0 / 0 |
| South | 788 / 41,169 | 0 / 0 |
| Checkerboard | 4 / 78 | 0 / 0 |

For the constant map the variance of 1 / (4π p) fell from 0.0009651
to 4.97e-7. This statistic estimates the integral of a constant under
the proposal. It can have high variance for a strongly nonuniform map.
For such maps [sky_sampling.cpp](../tests/native/sky_sampling.cpp) also
sums the density times solid angle deterministically. The largest
absolute mass error on the five fixtures was 1.1e-6, with no empty
intervals or reverse mismatches in 10,485,760 trials.

## Sunlight reflected by water

Consider two rays from a diffuse receiver toward a flat water surface.
A submerged ray can reach the sun after total internal reflection on
one or two vertical sides. A ray in air can reach it by reflecting from
the top. Both solutions move with the waves. A caustic far from the
nominal solar image can dominate a short render.

For a tank we reflect the *receiver* across candidate side planes and
solve for the transmitted disc on the moving upper surface in the
unfolded space. Reflect the resulting cone and both its differential
vectors back. Flipping the direction of an existing disc without moving
the receiver evaluates the waves at the wrong point. A broad lobe per
axis and one for the corner retain support for less regular banks.

[TankSunTest](../tests/TankSunTest.java) blocks the direct path. The
control puts a receiver on the other side of an absent wall and looks
through the same part of the water surface. At 48 × 32, 256 samples per
pixel, the largest difference between integrated green means across
X, Z and two-wall tanks at three times was 0.65%. Single-sample
relative second central moments ranged from 6.79 to 10.53. For the X
wall alone the earlier sampler measured 196,616 to 197,013. These are
controlled wave fields. A reflected receiver in another part of a
wind-driven lake need not have the same fetch.

A separate case points the sun *parallel* to a side. An aperture 31 mm
wide passes the reflected image at the chosen wave phase but excludes
the direct one. A flat directional survey misses the wall entirely. For
a nearby edge, try the unfolded receiver and check whether the projected
disc can actually reach that edge. In the same test at 256 samples per
pixel this changed the ratio to the virtual receiver from 0.95910 to
0.99848 and reduced relative variance from 2,653 to 7.55. The open tank
without a wall stayed black.

From a dry bank, intersect the reflected direction with an estimated
water level, verify the column *at the intersection* and try several
nearby levels as well. A negative animation time freezes the water but
still needs the survey. A broad elliptical GGX slope distribution models
the shrinking cross-plane error at grazing incidence. In independent
photo paths, rank 16 candidate directions by the predicted solar miss,
Fresnel and proposal density. Only one is traced. Surface visibility,
geometry, the actual interface normal and spectral throughput all come
from that traced path.

[ShoreSunTest](../tests/ShoreSunTest.java) uses a black sky, a solar
disc and a stop that removes all direct illumination. At 48 × 32, 512
samples per pixel, the expected reflected/direct ratio for still water
is 0.32563. With no water the blocked receiver is black.

| Receiver | Old ratio | New ratio | Old relative variance | New relative variance |
| --- | ---: | ---: | ---: | ---: |
| Above pool | 0.20011 | 0.32631 | 78,872 | 5.58 |
| Dry bank | 0.26377 | 0.32583 | 60,547 | 5.60 |

These are finite runs. A poor estimate at this budget need not indicate
a different limiting mean. Across the moving surfaces the largest
observed relative variance fell from 393,402 to 1,002. Rough water can
still take many samples.

### Conditional weights

Given K candidates with the same marginal proposal, select one with
probability pᵢ = ε/K + (1 − ε) sᵢ / Σs. For the bank ε = 1/8. Use a
uniform choice if every score vanishes. Multiply the selected path by
1/(K pᵢ). Conditional expectation over the selection then recovers the
arithmetic mean over the candidates, including any original MIS weights.
The ranking scores may be imperfect and the candidates may be correlated.
A cyclic rotation on the same 24-bit random grid gives each candidate a
uniform marginal, including the last stratum. The tests in
[resampling.cpp](../tests/native/resampling.cpp) and
[shore_reflection.cpp](../tests/native/shore_reflection.cpp) check the
estimator with zeros, tiny scores and signed signals and compare the
directional integral against quadrature. See [Talbot, Cline and Egbert,
*Importance Resampling for Global Illumination*](https://diglib.eg.org/items/7b8d7c38-ee96-4415-acdd-3dd164fa8fad).

## Stacked glass and ice

A captured aquarium contained 96 pairs of coincident, oppositely wound
pane caps. An internal cap could pop the medium halfway through a solid.
On the next exit the tracer could then apply a glass-to-air radiance
factor again. A pixel replay is helpful for finding the path. Its new
single-sample value says little about the expected energy.

The host recognises an exact matching pair of rectangular caps on an
integer block plane with another supporting face in each voxel. It
excludes different dyes, marked contacts, two-sided sheets without
volume evidence, partial overlaps and ambiguous duplicates. It masks
the triangles in the acceleration structure. Original quads and surface
identifiers remain available to edits, textures and emitters. At section
edges, a changed neighbour can require rebuilding the mask of the
unchanged section, including its displaced-water variant.

[PaneSeamTest](../tests/PaneSeamTest.java) compares two sections to a
single unsplit two-metre filter at 24 × 16 and 128 samples per pixel.
The camera sees a uniform lamp near normal incidence. The predicted
ratio for a second metre of this dye is about 0.601. Each row was also
reproduced with displaced water in the lower section.

| Backend | One metre | Joined | After unloading | After reloading | Unsplit |
| --- | ---: | ---: | ---: | ---: | ---: |
| OptiX | 70.38049 | 42.25650 | 70.38049 | 42.25650 | 42.25650 |
| Embree | 70.64007 | 42.41111 | 70.64007 | 42.41111 | 42.41111 |

[solid_seams.cpp](../tests/native/solid_seams.cpp) checks shape rejection,
axis permutations and exposing a previously joined cap. A stack split
between sections works in both upload orders. These rules intentionally
leave unrecognised custom model overlaps in the mesh.

## Reachable lamp probabilities

A strictly increasing CDF in float does not guarantee that every
interval can be drawn. The regression in [light_tree.cpp](../tests/native/light_tree.cpp)
assigns 95% of the mass to two end faces in a 1:4 ratio and spreads
5% uniformly over all 1,000,002 faces. Even though every endpoint was
distinct, 161,141 intervals contained **no** point on the previous
24-bit grid. A dim face may acquire a much brighter emission texture
or spectrum than its power estimate suggests.

Each global interval now owns a positive integer number of the 2³²
possible words. Binary search reads inclusive ends. A local cell
cuts the tree into at most sixteen groups, whose boundaries are on
the exact 24-bit grid. Within a group, [multiply-high with rejection](https://arxiv.org/abs/1805.10941)
draws a uniform integer offset into the same global intervals. Light
sampling and reverse MIS read the same masses. Tests cover both ends
of every global interval, small and coincident sets, the full-word
singleton, and conditional ranges. All faces were reachable and the
sum of reconstructed float probabilities was 1.0000000072.

## Equiangular sampling at grazing angles

For a lamp a perpendicular distance D from the camera ray, let A and
B be the signed distances along the ray from closest approach to the
ends of the scattering segment. The angular span is
atan2(D (B − A), D² + A B). Taking a difference of two absolute angles
loses the span for a short segment near a distant lamp's axis. Here
B − A is evaluated from the original endpoints. Sampling uses the sine
rule when the endpoints are on the same side and a rotation by at
most half the span otherwise. The target density follows
[Kulla and Fajardo](https://fpsunflower.github.io/ckulla/data/egsr_2012_volume_paper.pdf#page=4).

[equiangular.cpp](../tests/native/equiangular.cpp) deliberately includes
ill-conditioned cases. Of 1,836,800 probes, 410,792 old samples fell
outside the segment before clamping and 984,000 densities missed the
relative tolerance of 0.00002. After the change there were no such
failures. The largest relative PDF error was 4.23 × 10⁻⁷. The quantile
test brackets the returned distance by two adjacent float steps on
either side. The largest excess in CDF space was 1.75 × 10⁻⁷. A raw
CDF residual as large as 0.096 remains possible when a lobe only
0.1 mm wide lies hundreds of metres down the ray. MIS tests rescale
the three competing densities together between 10⁻³⁷ and 10³⁸.

[TankSunTest](../tests/TankSunTest.java) also covers a sun parallel
to the wall, with a 31 mm slot and waves at time 449.375 s. Part of
the refracted cone can reach the wall even when the flat central ray
cannot. Including the corresponding virtual receiver reduced relative
variance from 2652.53 to 7.55 at the same sample count. Tank / virtual
receiver green changed from 0.9591 to 0.9985. This finite run diagnoses
sampling efficiency. A noisy ratio in isolation does not establish bias.

The GPU [area light test](../tests/EquiangularTest.java) uses a single collision
in fog (0.58 m⁻¹) under a square lamp at height 1.5. For a point on the lamp and
a collision at t on the camera axis, changing variables to the inverse distance
to the point absorbs the projected solid angle into the integration measure.
The deterministic integral uses 128 bins on each axis. Measurements below use
64 × 40 × 4096 samples, seed 57121. The light-only column disables equiangular
sampling and the competing continuations. CV² denotes the second moment divided
by the squared mean, minus one.

| Offset (m) | MIS / integral | Light only / integral | MIS CV² | Light only CV² |
| ---: | ---: | ---: | ---: | ---: |
| 0.015 | 1.000147 | 0.997992 | 0.300 | 127.079 |
| 0.100 | 1.000360 | 0.997890 | 0.380 | 14.366 |
| 1.000 | 1.000250 | 1.000261 | 0.383 | 1.388 |
| 6.000 | 1.000062 | 1.000063 | 0.673 | 2.239 |

## Last water column at an opaque pool wall

[PoolWallTest](../tests/PoolWallTest.java) compares the last water column
at a wall to a control with the top plane extended behind it. A ray starting
on the wet side cannot see that extra surface. A lookup at the geometric point
on the voxel boundary can nevertheless select a dry cell. Querying the height
at the offset origin also lets the path tracer dismiss a virtual image that
would point through the opaque wall. Both the manifold connection and the
continuation must use the same guide.

A one-bounce test with the old coordinates gave CV² of 1251, 1321, 986 and
1425 across the four animated cases (48 × 32 × 384). With the offset lookup
and the virtual image still enabled, the numbers fell to 5.65, 5.36, 5.04
and 6.15. A separate test at two bounces, 640 samples, starting seed 13819,
isolates the weight error when only the ordinary walk is changed. Entries
are the green-channel difference between the wall and the extended plane
as a percentage of the latter. The last column is the ordinary walk after
removing the spurious virtual receiver.

| Axis and time (s) | Mismatched manifold | Matched manifold | Path tracing |
| --- | ---: | ---: | ---: |
| X flat | −16.871% | +0.098% | +0.093% |
| X 11165.300 | +11.531% | −0.154% | −0.120% |
| X 37.125 | +12.297% | +0.033% | −0.579% |
| Z flat | −16.850% | −0.006% | −0.098% |
| Z 11165.300 | +12.882% | +0.100% | −0.043% |
| Z 37.125 | +10.470% | +0.000% | +0.001% |

The corrected ordinary walk gave CV² from 2.17 to 3.59 on this set.
The manifold estimator remains opt-in.

## Lamp allocation under a fixed rendering budget

The camera sampler uses a small number of visibility probes in each light
cell to apportion samples between sky, key and emitters. Its first vertex
can rank eight lamp candidates, then trace a single visibility ray. A
uniform branch retains support even for a poor score. Compare the probes
and resampling together with `tools/bench/packets.py --test lamps
--shared-scale --width 240 --height 135 --runs 6 --ms 710 --first 91`.
The two arms share seeds within each pair. The second pair reverses the
order and starts at 97. The budget covers tracing, excluding scene setup.
Measurements used an RTX 5060 Laptop, path tracing and build
`cf1272d0ef0f123` before the later water changes.

**Gap** is the mean absolute difference in luminance between disjoint
pairs of independent films. **Variance** uses all six films. Each pixel's
divisor is its mean in the other pair of runs, floored at 5% of that
pair's frame mean. Variance uses the square of this divisor. Each entry
gives both percentage changes with the feature on. Negative gap or
variance means greater repeatability. Neither measure detects systematic
bias. The last column reports iterations at the fixed budget.

| Capture | Gap (%) | Variance (%) | Iterations (%) |
| --- | ---: | ---: | ---: |
| Cellar | −55.4 / −54.4 | −86.7 / −85.5 | 0.0 / −4.5 |
| Harbor village | −30.0 / −26.3 | −29.4 / −12.9 | −2.7 / −10.1 |
| Grotto | −25.8 / −25.4 | −43.9 / −43.6 | −4.9 / −6.5 |
| Lake | −14.0 / −12.2 | −29.6 / −28.1 | +4.9 / +1.2 |
| Cherry | −15.7 / −12.8 | −35.2 / −27.3 | +0.6 / −4.4 |
| Submerged reef | +6.4 / +5.6 | +14.3 / +14.5 | −12.5 / −11.3 |
| High view | +1.5 / +1.2 | +14.8 / −17.3 | −5.6 / −6.7 |
| Aquarium | −21.8 / −28.9 | −91.7 / −99.7 | −2.9 / +0.8 |
| Forest | −13.9 / −13.8 | −27.9 / −27.1 | −1.3 / −1.0 |
| Cellar with fog | −28.3 / −28.6 | −29.1 / −33.2 | −8.1 / −10.2 |
| Fog, equiangular only | −10.9 / −8.8 | −1.6 / +5.1 | −34.9 / −36.9 |

Both fog rows use density .08 at height 162.5, falloff 5 and g = .5.
The last row tests `--test equiangular` separately with local lighting on.
Every paired mean luminance difference was within two combined standard
errors. Rare bright pixels are still important. In the forest absolute
luminance variance **rose** by 24.6% and 18.0% despite better repeatability
in the relative measures. The very large variance changes at the aquarium
also depend on sampling rare paths. The reef regression is repeatable and
roughly consistent with the loss in iteration count.

## Recheck with moving water and lamp sampling

The same budget, resolution, ordering and statistics as above, using build
`3aa10cf26dd4e20`. **Wet** changes both the mesh Jacobian and the
[eight-way solar proposal](water.md#finding-the-sun-below-a-folded-wave)
(`--test fold-mesh`). **Distance** compares always trying the extra
equiangular lamp strategy against a decision using the probe near a
submerged camera (`--test adaptive-distance`). **Lamps** repeats the probe
and resampling test with these changes in place (`--test lamps`). Independent
repeats within a pair use the same scene, lights and shader program.

| Test | Capture | Gap (%) | Variance (%) | Iterations (%) |
| --- | --- | ---: | ---: | ---: |
| Wet | High view | −9.8 / −9.9 | +36.6 / −25.2 | −14.3 / −14.3 |
| Wet | Waterline | −6.7 / −6.5 | −52.2 / −69.6 | −8.1 / −11.7 |
| Wet | Submerged reef | 0.0 / 0.0 | 0.0 / 0.0 | 0.0 / 0.0 |
| Wet | Aquarium | 0.0 / +0.7 | +0.1 / +1.3 | 0.0 / −1.5 |
| Wet | Lake | −1.3 / +0.3 | −2.8 / +0.5 | +3.1 / −0.6 |
| Wet | Atrium | −0.5 / −0.8 | −1.6 / −3.1 | +1.1 / +1.7 |
| Distance | Submerged reef | −12.3 / −11.5 | −25.8 / −25.5 | +33.3 / +31.5 |
| Distance | High view | −0.6 / −0.5 | −0.9 / −1.1 | +1.4 / +1.4 |
| Distance | Grotto | −0.4 / −2.4 | −0.8 / −5.0 | +0.8 / +4.8 |
| Lamps | Submerged reef | −8.2 / −7.3 | −17.5 / −16.5 | +20.3 / +18.3 |
| Lamps | Aquarium | −23.3 / −27.0 | −92.5 / −99.7 | +0.8 / −4.5 |
| Lamps | Cellar | −55.3 / −55.3 | −86.0 / −85.7 | −3.6 / −5.6 |
| Lamps | High view | +3.3 / +1.9 | +98.6 / +1.5 | −9.0 / −8.8 |
| Lamps | Waterline | +4.9 / +0.5 | +3.2 / −36.9 | −10.5 / −4.2 |
| Lamps | Grotto | −26.7 / −26.0 | −45.2 / −44.6 | −3.0 / −5.0 |
| Lamps | Lake | −11.1 / −11.9 | −23.7 / −28.1 | −1.9 / 0.0 |
| Lamps | Forest | −12.5 / −14.6 | −25.0 / −28.7 | −4.8 / +1.8 |

All differences in frame means were within 1.6 combined standard errors.
The distance decision reversed the regression in the submerged reef.
An early version also skipped the extra strategy near a weak emitter
in front of a black wall. A probe can completely miss the lamp in this
case. The [camera check](../native/offline_render.cpp) now retains the
strategy within 48 blocks of an emitter, including the lens aperture.
[EquiangularTest](../tests/EquiangularTest.java) exercises that case.

The two coastal views still benefit less from local allocation. The solar
guide's gap improves in both. Variance estimates for the high view change
sign across the two pairs. The forest and cellar also show the cost of
optimizing relative noise. The absolute luminance variance there rose
31.2% / 17.8% and 6.7% / 6.1% respectively. Keep the raw renders when
investigating these tails. A denoised preview can hide rare contributions.

### Underwater proposals on crossing waves

The fixed-point estimate of a refracted solar direction can move very
little even when several distant surface points also map to the sun.
When the dimensionless fold estimate in `native/water_guide.cuh` rises
from 1.5 to 3, guides 6 and 7 reduce the probability of the local lobe
continuously to 30% of its old value. Sampling and density evaluation use
the same weight. This leaves both lobes and the underlying path proposal
available. Live default guide 2, the resolved disc, surface sheets and
image-source proposals are unchanged.

A controlled 80 × 48 pool sweep used depths 5, 9, 14 and 21 blocks and
solar elevations with vertical components 0.27, 0.43, 0.68 and 0.93.
The 48 configurations include both train and ocean waves, with and without
dispersion and participating water. Ratios are geometric means of per-scene
relative green-channel variance, from the signed film using an independent
set of seeds per row. The mean column is a ratio of average frame means.

| Independent films × spp | 5 | 9 | 14 | 21 | All | Mean |
| --- | --- | --- | --- | --- | --- | --- |
| 4 × 128 | 1.000 | 0.924 | 0.891 | 0.789 | 0.898 | 1.00001 |
| 6 × 192 | 1.000 | 0.896 | 0.891 | 0.794 | 0.892 | 0.99983 |

In each row, 23 configurations were identical, 24 improved and one
regressed. The largest first-row regression (1.178) fell to 0.824 in
the second row and 0.828 in a targeted 24 × 512 follow-up. Across the
six follow-up scenes, the 99.9th percentile of absolute pixel deviations
from each pixel's replicate mean, normalized by the frame mean, fell
to 0.744–0.916 of baseline. These are single-channel variance checks.
They cannot establish perceived noise or convergence on arbitrary water.

## Paired whole-frame energy checks

`tools/bench/packets.py` runs two matched seed groups in ABBA order.
The samples for the second group start after the first group. Keep
`--image-iterations` or `--samples` fixed to compare estimators at the
same work budget. Timing-limited frames can have different sample counts.
Use the per-seed `frames` means in `summary.json` to examine the tail.

A single photon can enter many film pixels. For each matched seed, subtract
the whole-frame linear luminance of A from B. The `paired` report averages
those differences across both groups and divides their sample deviation
by the square root of the number of pairs. This accounts for shared
paths within a frame and shared randomness across the two arms.
It does not establish convergence or rule out rare unobserved paths.
The per-pixel variance and shared-scale noise measures answer a different
question about how smoothly an estimator resolves the image.

Each run has a measurement log and a separate `.stderr.log` for native
and driver diagnostics. Run `python tests/test_bench.py` to check ordering,
missing pairs, repeated seeds and the sign and normalization of the report.

### Cold sun emission and pilot passes

The experimental `SPECTRALGI_DISC_PRIOR=1` starts a light path with a
camera-centred proposal on the plane normal to the sun or moon. The
launch keeps a 30% uniform disc proposal and a 10% uniform floor in the
histogram. Each bin in the sampling and reverse densities uses its actual
rounded CDF interval. Unusable training histograms keep the last good
table. The first sufficiently populated histogram replaces the proposal.

This is **off by default**. Compare with `--test sun-prior --mode 7
--shared-scale --width 192 --height 112`. A forced run without pilots
(`--adaptive pt-merged --tile-samples 2 --water-dispersion off
--image-iterations 8 --runs 20 --first 72221`) gave luminance variance
ratios of 0.060, 0.016, 0.014 and 0.420 in high ocean, submerged, aquarium
and pier views. The paired mean changes were within 1.5 standard errors.
This is a difficult short-budget case with heavy tails.

In normal Adaptive, pilot iterations already train the proposal before
any pixels reach the film. With `--adaptive merged --water-dispersion on
--image-iterations 24 --runs 9 --first 98222` the same four ratios were
0.946, 1.373, 0.966 and 1.880. A fifth view of the moving boat gave 1.013.
This does not support turning on the prior in ordinary photo runs.

## Local mist above sunlit waves

Use [LiveNoise](../tests/LiveNoise.java) on a stationary capture with a
visible reflected sun. The lake example used five bounces at 192×108,
the lower-left rectangle (53,36) of size 61×20, no height fog, and
these seven banks in world coordinates.

```text
-DfogVolumes=1078,63.45,823,6.8,1.12,3.2,.115|1086,63.52,826,9.4,1.37,6,.09|1086,63.35,819.75,8.5,.88,3,.08|1091,63.45,831,8,1.4,4.4,.12|1096,63.4,829,7,1.05,5.7,.13|1100,63.45,824.5,9,1.52,6,.08|1106,63.75,833,10,2.25,4.1,.095
```

Skip 64 frames, then group independent raw samples by eights. The
first interval used 4096 frames in spectral mode (1061), 6144 in RGB
(37). The variance is averaged over pixels and channels. The peak
is the brightest individual luminance sample over the measured region.
The large tails make the variance itself noisy. Do not compare the
absolute variance of the two modes as if they had the same cost.

| Walk | Change | Eight-frame RGB variance | Peak |
|---|---|---:|---:|
| Spectral | Previous air-side guide | 189.6 | 58634 |
| Spectral | Add only projected reflections | 101.3 | 58634 |
| Spectral | Change only the reflection coin | 12.15 | 13445 |
| Spectral | Both | 4.533 | 6978 |
| Spectral | Wind ellipse and new coin | 4.066 | 3131 |
| Spectral | Wind ellipse, coin and projection | 1.788 | 1855 |
| RGB | Previous reference | 6.616 | 14448 |
| RGB | Condition the band on reflection | 2.178 | 6550 |
| RGB | Also use wind ellipse | 1.613 | 3361 |
| RGB | Add projection | 1.134 | 3361 |

At RGB frames 6208–12351, the ellipse alone and with projection
gave 1.478 and 1.050 with mean luminance 0.7561 and 0.7549. At 19%
of the bank densities, a separate 3072-frame test gave 0.376 and
0.206. The second viewpoint on the pier used rectangle (35,12)
of size 112×44 and 3072 frames. It changed from 0.01073 to 0.01066.

The displayed result behaved differently. At 768×432 with DLSS, flags
1037 and 384 frames, adding projection changed the eight-frame RGB
variance in the dense test from 6.34e-5 to 6.37e-5, with median GPU
time 10.84 to 11.56 ms. Reversing order in thin mist gave 8.73e-5
with projection and 8.64e-5 without. Consequently the normal
reconstructed walk keeps the wind ellipse without the extra solve.

[solar_mesh.cpp](../tests/native/solar_mesh.cpp) intersects a separate
triangle surface and checks the projected directions for reflection and
refraction. Of 36000 reflection cases 19802 returned a usable projection.
For those, 82.6% of the sampled rays reached the solar disc, compared
with 22.1% from the mean plane. [shore_reflection.cpp](../tests/native/shore_reflection.cpp)
checks directional normalization and independently sums modal slopes.
These tests measure proposal quality. The path still traces actual
geometry and uses the full Fresnel factors.

## Unscattered primary image of a small disc

[DirectDiskTest](../tests/DirectDiskTest.java) integrates a known circular
image on the sensor, moving the projection and the pupil. The GPU
camera integrator measured 0.99915 with film shift and 0.99822 with
a shifted aperture, against a normalized target of one. The two half
apertures returned 0.50027 and 0.49996. Straight transmission through a
coloured film gave 0.96836 against 0.96626. A height layer and plume
returned 0.73598 against 0.73394. A subpixel disc measured 0.026765
against 0.026777.

On the same lake at 192×108, six pixels at (102,103) of size 2×3
dominated the total variance in 24 independent 128-sample images.
Their mean per-pixel luminance variance fell from 1.391e6 to 53400
with eight direct probes and 8402 with 32. Mean luminances were
21248, 21183 and 21166 respectively. Inspect the reflected region
separately. A full-frame absolute metric mostly tests direct visibility
of the source in this case.

## Scattering below waterfalls and boats

The [source check](../tests/native/entrainment.cpp) looks through a
14-block waterfall, 0.29 blocks below the surface. On the inner ten
blocks it samples 32 positions per metre, at 12 times per second for
a complete 32 s cycle. For the single core at each block centre the
mean optical depth was 1.00502. The one-cycle-per-block Fourier
amplitude divided by the mean was 0.35793. This was visible as a row
of bright spots. With two injection points, moving vertical extent and
broader parcels, the mean was 1.01128, the first harmonic 0.00636 and
the second 0.00595. The standard deviation over all samples divided by
the mean was 0.12039. The test integrates the mass of the full kernels
before clipping at the water surface. The sum agrees with the source
budget to 2 parts per million at every instant.

For the boat, the full-kernel integral fell from 0.62269 to 0.15432
after 0.9 s at a speed of 5 blocks/s. Halving the history interval
gave 0.62269 at the first instant. This test also checks suppressing
emission on land, a slow hull, seeking across the weather clock wrap
and changing the floating origin.

The [single-particle check](../tests/native/bubbles.cpp) integrates the
stored phase in solid angle at 97 wavelengths. The largest normalization
error was 3.43e−8. Sampling the envelope and evaluating the physical
phase gave a maximum ratio of 1.238461 in this check. The maximum L1
change of the tabulated phase from 2048 to 4096 samples of log radius
was 2.82e−5. This measures convergence of the radius integration at
fixed angular resolution. It cannot establish the size distribution
of bubbles below a particular waterfall.

[Overlapping ellipsoids](../tests/native/bubble_transport.cpp) compete
with a homogeneous spectrally selective water column. For 1,048,576
samples the no-hit, water-hit and bubble-hit probabilities were
0.130554, 0.332985 and 0.536461. Independent spatial integration gives
0.130669, 0.333197 and 0.536135. The maximum lane energy error was
0.000474. The [GPU query](../tests/BubbleTest.java) recovered the same
forward and reverse probabilities after sharing the angular calculation.
Two differently inlined versions had differed by up to 3.10e−6. Replay
at 430, 550 and 710 nm preserved both sampled PDFs and phase values.

[BubbleLightingTest](../tests/BubbleLightingTest.java) surrounds a unit
cloud with a white dome. A pair of tiny quads above and below puts
the eye and cloud inside the scene sphere where escaped water paths
are defined. Set water loss to zero in a graphics program. When limiting
the path to one scattering event, an independent integral over the film,
entrance distance, squared chord and azimuth gives 0.470248 at 550 nm,
including the unscattered 0.153176. Across the phase table the result
differs by less than 0.0015 from green. The GPU green channel gave
0.471739, compared with 1.000695 for unrestricted scattering and 1.000032
for an empty tank.

With a side lamp in a black tank, the one-event estimates from phase
sampling, lamp sampling and their mixture were 0.05409, 0.05389 and
0.05386. [The raw live check](../tests/BubbleLiveTest.java) uses a separate
tank with ordinary water and additional bounces. Green means with and
without explicit light sampling were 0.15183 and 0.15200 in RGB, 0.15529
and 0.15622 for the wavelength packet. Clearing the cloud gave 0.00118
and 0.00122 respectively. These checks concern energy and sampling
consistency within each walk.

## Mist beyond the surveyed water

A finite surface atlas and scene geometry have different bounds.
[shore_reflection.cpp](../tests/native/shore_reflection.cpp) places
the entire reflected disk beyond the edge of a surveyed pool, then
integrates its solid angle using the mixture of the air phase function
and the off-map proposal. With 262144 samples it gave 1.004991 times
the analytic solid angle. It also checks an off-map eye projecting
onto dry ground, a dry map, a surface receiver, height bounds and waves.

The harbour camera uses the saved `harbor-glide/stills/t04.sgscene`
with track row `0 11.5 64 -2 -13 -15 63 0`, `--at 0` and these options.

```text
--size 3840x2160 --integrator path --samples 256 --sun .096,.08,.98,.94,0
--height-fog .005,62.6,4.6,.43 --sky 3.3 --exposure .52 --rough-diffuse on
--rough-glass on --water-dispersion on --natural-water on --wet-surfaces on
--aerial on --denoiser none --look off --display perceptual
```

Use `Headless detail` with seeds 38, 9831, 201 and 720. Compare the
linear EXRs. Pair the same seed, crop and camera. In the test builds
only the direction proposal differed. On the current build set
`SPECTRALGI_WATER_GUIDE` to 7 or 8 to isolate this change.

For each pixel compute sample variance of Y across the four seeds.
Divide by the squared sum of a shared reference (the median over
the eight images) and a floor of 2% of the grand mean Y in that
crop, then average. This is an empirical relative variance. It is
sensitive to rare paths and differs from the film's self-estimate.
The last column counts pixel observations above Y=50 where the
shared median is below 3. The two upper crops overlap.

| Crop x,y,w,h | Mean Y before / after | Relative variance before / after | Bright observations before / after |
| --- | ---: | ---: | ---: |
| 2100,1460,280,154 | 2.1389 / 2.1362 | .8914 / .0904 | 37 / 0 |
| 1990,1550,288,178 | 67.058 / 67.059 | .5938 / .3949 | 49 / 22 |
| 1860,1850,400,160 | .29939 / .29977 | .2313 / .2326 | 0 / 0 |

The lower water crop saw no improvement. Instrumenting the first seed
in the central crop showed that the eight remaining bright observations
there were chiefly *direct* camera reflections of the sun. There is
no air scattering vertex to guide in those paths.

## Water as a camera mirror

A primary camera reflection into the small solar or lunar disc has a
compact contribution in pixel, lens and wavelength space. In the
GPU photo camera pass (independent PT, including branched PT) guide 9
uses separate sample nets for the direct and once-reflected disc.
Guide 8 keeps the direct net and estimates the reflection in the
ordinary camera walk. All other terms in the image are shared.
[Paths and exclusions](water.md#a-direct-reflection-in-the-camera).

Repeated the two upper crops from [the mist test](#mist-beyond-the-surveyed-water)
using the same binary for both settings and four seeds per setting at
256 spp. The table uses raw linear EXR data. For the RMS column take
the square root of the **average** of per-pixel sample variances of Y.
This weights absolute errors in bright pixels heavily. The relative
column instead uses the squared sum of the eight-image median and
the 2% floor from the mist test. GPU seconds are means over the four
seeds for each crop.

| Top left | Guide | Mean Y | RMS of pixel standard deviations | Relative variance | GPU s |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1990,1550 | 8 | 67.05859 | 53.190 | .0342 | 4.230 |
| 1990,1550 | 9 | 67.17544 | 4.113 | .0269 | 4.645 |
| 2100,1460 | 8 | 2.13615 | 4.126 | .0889 | 2.912 |
| 2100,1460 | 9 | 2.12844 | .634 | .0898 | 3.102 |

The error reduction is concentrated in the reflected highlights.
Median absolute-scale variance in the central crop stayed near .0085.
The second crop gives no clear benefit in the relative metric.
The shared reference changes between comparisons. Avoid comparing
the relative columns to another table. Four means cannot establish
convergence or equality of the estimators.

[DirectDiskTest](../tests/DirectDiskTest.java) also puts a horizontal
water plane four blocks below the pupil and a solar disc at the zenith.
Measured normal-incidence reflectance was .0204227 against .0204257
from the fixed index of 1.3335. A film above the camera, visible on
the reflected segment, measured .96708 relative to a clear view
against .96626. Half occlusion measured .50046. With a six-blade lens,
a wider Gaussian and dispersion, half occlusion measured .50079 and
the integrated image measured 1.00756 relative to the fixed-index
pinhole reference, after accounting for the field of view.

A second comparison includes a 5 m exponential layer starting at eye
level and the same finite plume used for the direct disc. At density
.032 per metre the direct reflection traverses two 4 m segments below
the eye and the entire upper column once. The expected ratio to a clear
view is exp(−.032 × 13 − 16 × .14 / 15) = .56817. The observed ratio
including scattered light in the sensor crop was .57504.
