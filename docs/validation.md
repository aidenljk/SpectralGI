# Forests, Adaptive rendering and underwater validation

[Jump to the SpectralGI 0.6.0 measurements](#spectralgi-060) for game memory, water, foliage and offline photographs.

12 December 2026, Windows, RTX 5060 Laptop GPU. The baseline is v0.1.0. The final v0.2 test build
(`f0fb975b43ce5a40196362fa011df442e923c9a2e6cd483ce1723286137c4f7e`) predates the version bump.
Comparing uncompressed jar entries with the historical `spectralgi-0.2.0.jar`
(`e083d66d3f5866d377e0a50422970944ea635298b090d5cd9a38c21ddf420c94`) found one change:
the version in `fabric.mod.json`. All 97 classes and 13 native binaries match. Both hashes are SHA-256
identifiers for specific builds. The water tables are separate timed runs with the corrected surface kernel.

## Real-time forests

The real-time renderer filters the colour of visible leaf texels, anchors cutout coverage to the face
rather than the frame and groups leaf orientations into sprays. Shadow rays still see the original gaps.
Leaf metering accounts for transmission. A daylight curve opens deep shade and separates sunlit midtones
without feeding the curve back into the meter. F7 offers quarter-stop adjustments; More has exposure
lock and aerial perspective.

Reconstruct the distance fade with the primary surface. A conservative depth for occlusion is a bad
fog distance: a near twig can darken several distant pixels. The sky behind cutouts is captured before
terrain, not sampled from a second rasterized tree. The far field and the compositor use the same depth
test to avoid sky pinholes. Static display history has a minimum update weight of 1/8. A small pure
rotation reads the previous **unblended** frame. Translation and zoom do not use this filter. OptiX
without RR estimates coverage with eight extra visibility rays only at silhouettes and meters once.

The baseline is the v0.1.0 release with only `Benchmark.class` replaced for matching instrumentation.
Custom, 7 chunks, 12 bounces, cache on, flags 1, 2560 x 1600 output, 853 x 533 internal, DLSS RR unless
noted. World time 3400, animation time 12, 260 measured frames per view. Each row compares the last N
consecutive screenshots. The tests reject frame gaps, unexpected camera movement and resolution changes.

| View / crop (left, top, right, bottom) | N | v0.1.0 edge MAD | v0.2 edge MAD |
| --- | ---: | ---: | ---: |
| Still, distant pines (1730,630,2140,960) | 32 | 10.43 | 0.46 |
| Pan 4 degrees/s, pines (1400,630,1750,920) | 32 | 14.96 | 1.65 |
| Pan 1 degree/s, leaves (62,20,1320,645) | 32 | 1.89 | 1.23 |
| Still, same leaf crop | 32 | 0.72 | 0.21 |
| Backlit crown, full | 32 | 1.59 | 0.33 |
| Pan 1 and tilt -1.6 degrees/s, full | 32 | 4.32 | 1.77 |
| Forest from above, full | 32 | 1.89 | 0.34 |
| Pine pan, trace capped at 5 chunks | 24 | 14.99 | 8.76 |
| Pine pan, OptiX instead of RR | 16 | 29.10 | 10.65 |

MAD here is mean absolute difference of 8-bit display luma on edges, **not** motion in pixels.
Both images are warped half a step using the logged camera, not optical flow. The sum of absolute
horizontal and vertical two-pixel differences must exceed 40 in the midpoint image. Full views exclude
an 18-pixel border. The host-copy fallback measured 10.62 on the same pine pan (no RR). Both fallback
paths still shimmer more than RR with automatic radius. Section uploads can change the scene.

In the final under-canopy pan frame the fraction of the leaf crop below 16 fell from 20.33% to 7.95%;
above 226 it fell from 0.81% to 0.38%. Mean luma in shade was 65.6 vs 128.5 on the sunlit side. Leaf
gradient also fell from 17.98 to 13.72. Lower edge error alone is not proof of sharper detail; in a
shaded ground crop (1010,994,2010,1570) edge MAD actually rose from 0.82 to 0.89.

To repeat on a private stationary spectator view, use `-Dspectralgi.qaBackground=true` with
`pauseOnLostFocus:false`, `-Dspectralgi.qaWorldTime=3400`, `-Dspectralgi.qaTime=12`,
`-Dspectralgi.qaBurst=32`, `-Dspectralgi.qaPan=4` and `-Dspectralgi.qaTilt=0` in the QA launcher.
Burst turns advance at a fixed 1/60 s per rendered frame. The ridge and pan start at
`988.5 116 835.5 330 19`, the leaf view at `1002.5 69 853.5 343 1` (x y z yaw pitch).
The world is not distributed. The following tools use Python, NumPy and Pillow:

```powershell
python "$repo/tools/qa/burst.py" $pan --track 330 19 4 0 --crop 1400 630 1750 920
python "$repo/tools/qa/burst.py" $canopy --track 343 1 1 0 --crop 62 20 1320 645
python "$repo/tools/qa/flight.py" $oldCustom $custom $oldAdaptive $adaptive $auto --ticks 10 210
```

## Why the water sparkled

For a camera already in water, the troublesome path reaches a medium collision directly, then crosses a specular chain to the sun or another small emitter. Sampling the phase function rarely finds the refracted sun. Connecting a photon to the camera can have a large inverse-square weight near the lens. Reconnecting wavelengths on a refracting **camera** chain does not address this path.

Consistent Adaptive now gathers caustic water photons along the unbent camera segment on path-traced tiles. It evaluates the segment before sampling free flight. The disk estimate divides by emitted light paths and disk area, applies spectral transmittance and the phase function, and uses the collision weights already in the map. The corresponding PT hits and light splats both yield to the beam, even for an empty query. Bidirectional tiles keep their own estimator. Unbiased mode does not use this kernel.

- With volume radius R, each slice is at most R long and the disk radius is sqrt(3) R / 2. The cylinder fits inside a sphere of radius R. The query checks eight buckets, verifies the actual cell, and uses half-open slice boundaries. It samples at most four slices with a common random offset and inverse inclusion weighting.
- The water grid excludes fog and shares buckets across spectral branches. Queries check lane compatibility where required. Water collisions now count toward the nonempty-caustic decision. A map with no surface caustics could previously turn off useful medium estimation.
- A within-pass difference also includes noise from selecting beam slices. Assigning it all to the camera can leave too few light paths. While the beam is active, raise the minimum to six times the active merging pixel count, capped at 786432. The optimizer can still select a larger count. The initial volume radius scales the surface radius by clamp(0.5 / radius, 6, 10). It shrinks with the existing 3D schedule. Finite radii can soften detail and leak across thin geometry.
- Counts for edge tiles use their real pixel area in timing and allocation. Reported per-sample costs are microseconds. The controller still uses past iterations only and excludes measuring iterations from the accumulated image.

## Equal-time reef experiment

The [protocol](https://github.com/aidenljk/PRISM/blob/main/bench/reef.md) gives commands for `tests/ReefBench.java`, the snapshot hash, independent seed pairs and the exact statistic. The private game capture is excluded. The control sets `SPECTRALGI_PTC_OFF=16` in the same binary. Both arms use the corrected grid. Reset the variable before normal use.

| Water dispersion | Time per seed | Seed pairs | Paired relative MSE, control | Beam and budget | Mean Y change |
| --- | ---: | ---: | ---: | ---: | ---: |
| Off | 22 s | 2 | 0.14791 | 0.03022 | −0.36% |
| On | 18 s | 1 | 0.34392 | 0.07086 | +0.27% |

Raw 480 × 270 linear RGB, strict transport, volumes enabled, no denoising or manifold sampling. The
79.6% and 79.4% reductions measure variation between seeds. The view and first pair were used for
tuning. Both arms reject photons on other planes. The change combines the beam, photon floor and
starting radius. Regional luminance shifts on a 4 × 3 grid ranged from −2.6% to +0.5% and −2.5% to
+3.8% respectively. A common bias cancels in the difference. No general speedup follows.

## Why the steps glowed

In a second view at noon, switching off the beam did **not** fix an overbright wall. A radius test in
three dimensions admitted photons from a horizontal tread on a vertical riser. The wrong receiver's
grazing cosine magnified their contribution. Surface mergers now also require aligned geometric planes:
absolute normal dot product above 0.9999 and normal separation below 0.001 blocks. Opposite orientations
are allowed for transmission. This does not restore missing kernel area at an edge.

| Estimator | Mean linear Y | Row 2, column 4 of 4 x 3 |
| --- | ---: | ---: |
| Legacy beam, distance only, 2 x 22 s | 0.881148 | 2.076498 |
| Corrected control, 2 x 22 s | 0.577138 | 0.450418 |
| Corrected beam, 2 x 22 s | 0.577023 | 0.449669 |
| Independent PT, 60 + 60 + 120 s | 0.579575 | 0.445410 |
| Independent BDPT, 90 s | 0.582281 | 0.456089 |

The three PT means are pooled by sample count (9595, 9612, 17987), not elapsed time. The corrected
beam is 0.44% below pooled PT overall; individual regions differ by -3.3% to +1.3%. References are
noisy. The paired statistic fell from 0.008741 to 0.004298 **between the two corrected arms**.
See [noon.csv](https://github.com/aidenljk/PRISM/blob/main/bench/results/noon.csv).

## Checks and limits

The GPU's non-merging Adaptive mode draws a fresh packet **per connected
pair**. Both endpoints use the index of the paired light subpath, including
when several camera paths reuse it. Light tracing develops its own splats
in RGB. A pass-wide draw used to make all pairs fluctuate together.
The iteration key remains independent of the previous packets seen by the
tile selector. This applies to measuring iterations too. Conditional
unbiasedness relies on a fixed number of image iterations. A time stop,
a noise stop or a finite merge kernel falls outside that argument.
The production allocator uses fixed-point updates with hysteresis, not an exact optimization.

The merging passes of VCM, PPM, SPPM and Adaptive share one wavelength packet
across the image. A dispersive interface can leave only the hero wavelength.
A sequence that covers the original alias slots evenly can still leave the
whole image with a cast. The host [orders the tickets](../native/transport/photon_packets.h)
by 4 nm hero band, then by the signed RGB sum for a unit spectrum in alternating
directions. This order covers dispersive jobs and custom wavelength proposals.
With both dispersion switches off and the standard proposal, all lanes survive.
Use a [second permutation](../native/transport/photon_order.h) of 4096 groups
whose responses complement each other. This accounts for narrow lines and
the measured solar irradiance at 0.025 nm spacing. Rebuild the table with
`python tools/spectrum/pair.py --photon` and NumPy. An independent integer
permutation inside each group preserves the 24-bit ticket domain.

A shifted base-2 radical inverse selects a ticket. The raw alias interval,
jitter, lane and probability of every ticket are preserved. CPU and GPU
use separate shifts. Resume indexes each sequence by its own pass counter.

The [host regression](../tests/native/photon_packets.cpp) exhausts the 24-bit
domain for both the default proposal and a 532 nm proposal. It also compares
512 shifts at three stopping points against the former raw-slot rotation.
For a unit spectrum, the hero RGB RMSE at 128 passes fell from 0.11223 to
0.00814. Summed variance across thirteen Gaussian lights between 420 nm and
660 nm fell to 0.709 of the baseline at a 1 nm standard deviation and 0.414
at 10 nm. These numbers isolate wavelength selection. Geometry, visibility,
medium transport and merge error are outside this measurement.

With intact packets, the test additionally compares the new order to
the hero order over 1,024 shifts. At 128 passes the summed RGB variances
are 0.310× under the measured solar spectrum, 0.491× across the narrow
lamps and 0.213× across broad lamps. At 512 passes a constant unit
spectrum has 1.08× the old mean squared error, with RGB RMSE near 0.00026.
The solar and lamp variance ratios remain below 0.65 at that count.

Cold automatic Adaptive first measures 4 bidirectional and 16 path-traced passes. The queue keeps
the stream index separate from the image count, including at zero. A one-iteration photo used to
finish with an empty EXR. Cold consistent and non-merging runs and forced BPT and PT runs each
produced one finite, non-black image estimate. A checkpoint restores sums and indices, not guides.

`AdaptiveTest` now defaults to an independent reference seed. Previously the PT candidate could share its entire sample prefix with the reference. For a reproducible reference workload, run the following from an empty directory with absolute jar and repository paths, once with each control setting.

```powershell
foreach ($mask in 0,16) {
    $env:SPECTRALGI_PTC_OFF = "$mask"
    java --enable-native-access=ALL-UNNAMED -cp $jar "-Dscene=pool" "-Dunder=true" "-Druns=PT,AC,GPT" "-DrefBatches=30000" "-Dms=6500" "$repo/tests/AdaptiveTest.java"
}
Remove-Item Env:SPECTRALGI_PTC_OFF
```

The synthetic pool looks down at a nearby floor. Its 120000-sample PT reference remains noisy. Consistent
Adaptive completed 437 image iterations with the beam and 475 without. Relative MSE against this reference
was 7.800 and 7.798 respectively. The three channel means were within 0.7% of the reference in both arms.
The extra work brought little benefit here. The pool statistic uses luminance against PT, **not** differences
between two RGB renders. In the room, equal-time relMSE was 0.00501 for PT, 0.00321 for consistent Adaptive
and 0.00295 for non-merging Adaptive. These are single runs, not a ranking across scenes.

`OpticsCheck` passed. `CheckpointTest` resumed at 136 and 306 image iterations and finished at 680.
`Review3Test` with film shift (+0.3, -0.2) had a largest channel difference of 0.56% vs PT across its
BDPT, VCM and MLT cases. A shorter separate PPM check reached 1.51%. See the independent
[beam checks](https://github.com/aidenljk/PRISM/blob/main/bench/beam_check.py) and
[`tests/native/probe.cpp`](../tests/native/probe.cpp) for support and plane tests.

## Real-time preset

The game preset chooses path depth and resolution, **not** the offline estimator. The controller skips
six warm-up timings, bounds a single timing at three budgets and checks actual misses in a 32-frame window.
Twelve consecutive samples over 135% of budget allow a downgrade after 0.5 s. Resolution changes wait at
least 2 s for urgent, 3 s for sustained and 10 s for marginal overload. An upgrade requires 15% headroom.
A failed rung is blocked for 30 s. DLSS Auto shares the timing rules; the non-DLSS path has its own scaler.

```powershell
javac -cp $jar -d $out "$repo/tests/FrameBudgetTest.java" "$repo/tests/ResolutionTest.java"
java -cp "$out;$jar" dev.spectralgi.FrameBudgetTest
java -cp "$out;$jar" dev.spectralgi.ResolutionTest
```

At a 15 ms budget a single 250 ms stall near the limit kept the 1280-pixel width. A sustained
sequence of 250 ms frames used to be ignored as outliers; the scaler now stepped down to 1056.

### In-game frame pacing

`tools/instance/create_flight.py`, `-Dspectralgi.qaFlight=true`, 900 frames per run, no screenshot burst.
The rows use only the same 160 blocks, server ticks [10,210), about 10 s each. Same display and render
distance as the forest captures, CUDA/GL. Widths are measured inside the segment. P50 and P95 are nearest ranks in ms.

| Run | Width | Frames | Missed ticks | FPS | Wall P50 / P95 | GPU P50 / P95 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| v0.1.0 Custom | 853 | 770 | 0 | 76.91 | 11.28 / 28.74 | 11.81 / 13.03 |
| v0.2 Custom | 853 | 683 | 0 | 68.43 | 14.01 / 20.20 | 11.60 / 14.07 |
| v0.1.0 Adaptive | 1280 then 853 | 549 | 1 | 54.89 | 16.85 / 40.90 | 16.78 / 19.13 |
| v0.2 Adaptive | 853 | 673 | 0 | 67.31 | 14.31 / 20.53 | 11.74 / 14.46 |
| v0.2 Custom, DLSS Auto | 853 | 684 | 0 | 68.52 | 14.07 / 20.17 | 11.58 / 14.19 |

The new default limits queued tracing to one frame. Custom traded average throughput for shorter long
frames. The v0.1.0 preset stayed at 1280 for 360 measured frames; the v0.2 preset had already stepped down
in warm-up. This is **not** a same-quality speedup. The GPU budget is not a wall-time guarantee. The film's
chart uses the full 900-frame Adaptive run, including the parts outside the matched segment.

## Wavelength reconnection at equal time: a rerun

For the walkthrough film, the coast view of the reconnection paper (camera above the water, water dispersion on)
was rendered again with reconnection off and on (`SPECTRALGI_RECONNECT`), 60 s each, consistent Adaptive, no
denoiser, on an idle RTX 5060 Laptop GPU. The numbers are the renderer's own variance-based relMSE estimate, not an
error against a reference image.

| Size | Build | Off → on | Change |
| --- | --- | --- | ---: |
| 640 x 360 | original build ([`recon_ab.txt`](https://github.com/aidenljk/PRISM/blob/main/bench/results/recon_ab.txt)) | 0.0345 → 0.0184 | -47% |
| 640 x 360 | v0.2 release jar | 0.0297 → 0.0206 | -31% |
| 640 x 360 | working tree, by hand, seeds 1 and 2 | 0.0242 → 0.0233, 0.0254 → 0.0234 | -4%, -8% |
| 640 x 360 | working tree, `figures.ps1`, seeds 1 and 2 | 0.0300 → 0.0233, 0.0256 → 0.0301 | -22%, +18% |
| 1280 x 720 | v0.2 release jar | 0.0781 → 0.1330 | +70% |
| 1280 x 720 | working tree, by hand, seeds 1 and 2 | 0.0842 → 0.1226, 0.0855 → 0.1220 | +46%, +43% |
| 1280 x 720 | working tree, `figures.ps1`, seeds 1 and 2 | 0.0817 → 0.1415, 0.0866 → 0.1347 | +73%, +56% |

The second pair of each size ran in the opposite order. A reconnected iteration cost about twice the GPU time (about
540 against 1130 iterations at 640 x 360, 165 against 290 at 1280 x 720). The working tree differs from the release
by the film director and traced entities; the offline estimators were not changed on purpose. Rows of one size and
build differ by the run-to-run variation of a time-limited Adaptive run (the same seed gave 0.0242 and 0.0300
without reconnection). A first pair at 1280 x 720, taken while a video encode
loaded the CPU, gave 0.0925 → 0.1436.

At 1280 x 720 reconnection lost in every pair. At 640 x 360 it won in five of six pairs, by less than the original
record. Longer renders, other scenes and the error against a reference were not measured. The walkthrough therefore
says that a reconnected sample is cleaner and costs more, and that it does not always pay at equal time; it shows the
four `figures.ps1` pairs and the reference program's ratios (variance per sample / 4.27, time per sample x 11.9,
[`recon_ref.txt`](https://github.com/aidenljk/PRISM/blob/main/bench/results/recon_ref.txt)).

```powershell
powershell -ExecutionPolicy Bypass -File "$repo/tools/film/tech/figures.ps1" -Out $renders -Jar $jar `
    -Scene $stills/cherry.sgscene -Water $coast -Job $stills/adaptive.job
```

A split screen of path tracing against Adaptive at equal time was planned for the same film and dropped. In the
cavern of the short film (1280 x 720, 90 s each, no denoiser, a video encode loading the CPU during both runs) the
estimates were 0.0350 for path tracing alone and 0.0457 for consistent Adaptive, which chose no bidirectional tile
at that size and time. For a consistent estimator the estimate leaves out the merging bias. This is one pair
without a reference, not a ranking. The film shows the tile decisions of the 2560 x 1440 still instead.

## Water regions and cost

The following v0.5 development experiment compares reconnection **on / off**.
Both development arms set `SPECTRALGI_SOLAR_MIS=1` and
`SPECTRALGI_DISC_PROPOSAL=0.75`. The release defaults for both are zero.
The experiment keeps the number of passes fixed. It is separate from the timed reef runs
above. Use a scene with water dispersion and force the path tracing arm of
Adaptive, one sample per pass, 64 passes at 480 × 270. Pair the 12 seed
values between arms and keep signed linear sensor RGB, before any display
or firefly processing. Device was a GeForce RTX 5060 Laptop GPU.

| View | Median GPU time | Whole frame | Water [95% bootstrap] | Dry | Water chroma |
|---|---:|---:|---:|---:|---:|
| Coast | 1.580 | 0.207 | 0.205 [0.122, 0.765] | 1.514 | 0.145 |
| Lake | 1.192 | 1.179 | 0.801 [0.662, 0.906] | 1.191 | 0.331 |
| Oblique | 1.329 | 0.794 | 0.750 [0.702, 0.798] | 1.328 | 0.691 |
| Ramp | 1.441 | 1.065 | 1.060 [0.935, 1.143] | 1.432 | 1.043 |
| Sea | 1.251 | 1.253 | 1.254 [1.204, 1.295] | 1.253 | 1.215 |

For each pixel and each channel compute the sample variance over seeds.
Take the weighted sum with weights (0.2126, 0.7152, 0.0722) and divide
by `(max(0, Yref) + 0.04)^2` using an independent PATH reference.
For chroma subtract the sample's luminance from each channel first.
Sum over the region and multiply by the median GPU time for **all** the
tiles, including pilots and excluding compilation. Compare these products.
An independent primary geometry mask on the CPU ignores wave displacement
and lens blur, so the region label is approximate near the shoreline.
Resample whole seed pairs, preserving each pair's frame timings.

The coast is sensitive to rare hot samples. Its paired permutation test
on water gives p = 0.306 despite the bootstrap interval. For the ramp
p = 0.794. A lower work estimate on one crop cannot establish correctness
or justify switching the entire frame. Check means against an independent
reference and test occluded foreground, reverse support, and film deposits
separately. These results are specific to spectral offline rendering.

### Repeat on the first 0.5.0 candidate

We repeated this fixed-pass experiment with 12 fresh seed pairs in
each view. The first candidate left both solar controls at their default
of zero. Each group of three seeds ran both treatments. Reconnection
ran second in groups one and four and first in groups two and three.
Each of the 120 images used 64 calls and 64 image iterations.
The table uses the same regions, reference and on / off ratios.
The release added a real-time depth pass for torches. Both builds
carry the same offline GPU program (SHA-256
`e60cd23ee3a726c3bc73c2366281cb9a185f920a9be6a44afa6be90d556f51bb`).

| View | Median GPU time | Whole frame | Water [95% bootstrap] | Dry | Water chroma |
| --- | ---: | ---: | ---: | ---: | ---: |
| Coast | 1.689 | 0.241 | 0.237 [0.152, 0.334] | 1.644 | 0.166 |
| Lake | 1.171 | 1.107 | 0.786 [0.730, 0.829] | 1.166 | 0.342 |
| Oblique | 1.329 | 0.685 | 0.649 [0.555, 0.763] | 1.327 | 0.572 |
| Ramp | 1.490 | 1.105 | 1.101 [0.996, 1.207] | 1.492 | 1.074 |
| Sea | 1.282 | 1.285 | 1.295 [1.276, 1.328] | 1.281 | 1.358 |

All regional estimates charge the full cost of the frame, even for the water
chroma column. The GPU time ratio includes rendering calls and excludes
compilation. Between these two tables the binary, the solar controls
and the seeds changed. Their difference does not isolate any one cause.
To choose a setting for a final frame, use separate pilot images,
fix the sample count and start again with fresh random streams.

## Films

Three films replace the launch film on the site; [`tools/film/README.md`](../tools/film/README.md) has the scripts
and commands. Their sources (takes, renders, music) are not part of the repository.

- *Where the Light Reaches* (2:00) is cut from fifteen third-person takes of the real-time renderer: 2560 x 1440
  output, traced at 1707 x 960, DLSS Ray Reconstruction (quality), 12 bounces, ReSTIR DI and GI, neural radiance
  cache, 24 frames per game second on the director's clock. The player is path traced; the game draws other
  entities. Exposure is fixed per shot. `14-fall` adds an invisible emissive block display for the dragon's death
  rays, `05-village` five lamps (two torches, three lanterns) and `09-portal` the missing obsidian of a ruined
  portal: props, placed by the script.
- *Measured Light* (1:26) shows offline renders only: the five graded cinema shots below and eight Adaptive stills
  of the short film's locations (2560 x 1440, 5 to 9 minutes each on the RTX 5060 Laptop GPU, Open Image Denoise),
  with slow moves over the stills.
- *How Light Travels* (3:01) is drawn in a browser from `tools/film/tech/script.json`. Its diagrams are schematic
  (the dispersion diagram says that it is exaggerated). Its raw images are plain path tracing after 1 to 1024
  samples per pixel, one real-time walk without a denoiser and with Ray Reconstruction (both traced at 1707 x 960),
  a render without reconnection and the reef pair of the experiment above. The tile map is the final decision of
  the cavern still's own render; that still and the kelp still behind the absorption curves are denoised.

GPU time per frame of the fifteen takes, as recorded by the director (`frames.csv`; RTX 5060 Laptop GPU, nothing
else on the GPU). Over all 3120 frames: 14.3 to 36.9 ms, median 25.0 ms.

| Shot | Frames | GPU ms min / median / max |
| --- | ---: | ---: |
| `01-dawn` | 264 | 19.6 / 22.0 / 25.5 |
| `02-cherry` | 216 | 25.4 / 28.9 / 30.3 |
| `04-forest` | 192 | 25.3 / 26.5 / 31.3 |
| `03-kelp` | 216 | 29.0 / 35.7 / 36.9 |
| `05-village` | 240 | 22.0 / 23.9 / 27.1 |
| `08-cavern` | 240 | 24.5 / 25.2 / 26.6 |
| `08b-diamonds` | 192 | 24.6 / 25.3 / 26.1 |
| `09-portal` | 264 | 21.1 / 24.8 / 26.7 |
| `10-nether` | 168 | 25.3 / 28.8 / 34.6 |
| `11-stronghold` | 216 | 23.9 / 26.3 / 27.8 |
| `12-end` | 156 | 14.3 / 16.6 / 22.8 |
| `13-bow` | 96 | 16.0 / 17.3 / 22.1 |
| `14-fall` | 228 | 18.9 / 20.9 / 22.3 |
| `15-egg` | 144 | 16.9 / 17.4 / 21.9 |
| `16-home` | 288 | 19.8 / 22.6 / 27.8 |

The time is the traced and reconstructed frame on the GPU. It excludes the game's own work, the read-back and the
encoder, which is why the takes were recorded on a virtual clock and not at play speed.

## Earlier film masters

These are the films of the v0.2 launch, kept for reference; the site no longer shows them. Of their private inputs
only the graded clips still exist (see the development log, 2026-12-13).


Supply graded 2560 x 1440, 24 fps BT.709 ProRes files named `harbor-glide.mov`, `harbor-village.mov`,
`cathedral-nave.mov`, `grotto-push.mov` and `sakura-stream.mov`. The stream source has its isolated
frame 154 flash repaired from its two graded neighbours. The edit avoids the jump at 128, uses moving
handles on either side of the waterline and cuts around grotto occlusions. Python 3.10+, NumPy 1.22+,
Pillow 10+, FFmpeg with libx264 and the local fonts named in
[`plates.py`](../tools/promo/showcase/plates.py) are required. Fonts and original shots are not bundled.

```powershell
$edit = "$repo/tools/promo/showcase/films.py"
python $edit $clips $out film --web $web
foreach ($cut in 'zh','en') {
    python $edit $clips $out $cut --reef $reef --noon $noon --flight $adaptive --web $web
}
```

`$reef` and `$noon` are the parent directories in the PRISM protocol. Include `legacy-beam` and the
three PT runs in `$noon`. `$adaptive` holds `frames.csv` and `minecraft.png` for the 900-frame flight.
The walkthrough distinguishes ray diagrams, seed-difference heatmaps (not estimator assignments),
linear EXR measurements and a GPU-time trace over the final still. Reproducing the exact film requires
these private inputs. The script synthesizes the stereo score, titles and posters. The showcase runs
32 s, each walkthrough 44 s. Omit `--web` for masters only; the site copies are 1080p with chapter keyframes.

### v0.2 launch film

The 84 s cut opens with the graded offline film, crosses into the walkthrough at 0:29 and shows an in-game
comparison at 1:13. `$leavesOld`, `$leavesNew`, `$panOld` and `$panNew` are the capture result directories
for the matched 1 and 4 degree/s pans above, in v0.1.0 / v0.2 order. Each needs `frames.csv` and 32
consecutive `burst-NNN.png` files. The canopy wipe uses the last frame. Each pine crop is enlarged 3x
by nearest neighbour at 1440p, holding each frame for three film frames without optical flow.

```powershell
foreach ($cut in 'zh','en') {
    python $edit $clips $out $cut --crf 14 --reef $reef --noon $noon --flight $adaptive `
        --launch $leavesOld $leavesNew $panOld $panNew
}
python "$repo/tools/promo/showcase/covers.py" $clips $out $fonts
```

The launch titles also use `simsun.ttc`. For the covers, `$fonts` contains the variable fonts `Archivo.ttf`
and `NotoSansSC.ttf`. The covers combine the two sides of the waterline for a poster, not a test image.

## SpectralGI 0.6.0

These tests ran on a single GeForce RTX 5060 Laptop GPU with 8 GiB
of dedicated memory on Windows. The NVIDIA driver reported 621.47.
All percentages compare B with A. A decrease in time means the renderer
finished the same task sooner. Treat small changes cautiously, especially
when reversing the test order changes the sign.

| Release | SHA-256 of the Windows Fabric JAR |
| --- | --- |
| 0.5.0 | `2cc27a17b9120e7a569bd146cb1c8f22e98a45bcea0eb465682eaf268cca3966` |
| 0.6.0 | `37900f43160efdac4059fb9cd3007bb2eda348d4136852216830d661dc53ebc0` |

The [development log](devlog.md) also covers earlier prototypes. Each
test below specifies whether the comparison changes the JAR, a memory
budget, or a rendering option. The capture set includes synthetic pack
stress tests. No particular commercial resource pack is required.

### High-resolution material sets in a running game

Each launch rendered four views of the same world copy, including
modified leaf geometry and close-ups of reflective blocks. All 20
launches used five bounces, an 800 × 450 internal view, a 1600 × 900
output and DLSS Ray Reconstruction. For each row the order was A, B,
B, A. Take each statistic per launch, then average the two A and two
B values. All sizes in the last four columns are MiB. See the
[Windows measurement procedure](testing.md#track-the-games-gpu-allocation-on-windows).

| Material sets × pixels | A → B | Peak working set | Private commit peak | Dedicated GPU peak | In-world dedicated GPU median |
| --- | --- | ---: | ---: | ---: | ---: |
| 10 × 128 | 0.5.0 → 0.6.0 | 2,733 → 2,542 (-7.0%) | 4,483 → 4,372 (-2.5%) | 1,313 → 1,379 (+5.0%) | 1,308 → 1,344 (+2.8%) |
| 10 × 512 | 0.5.0 → 0.6.0 | 2,927 → 2,585 (-11.7%) | 4,752 → 4,526 (-4.8%) | 1,415 → 1,411 (-0.3%) | 1,410 → 1,375 (-2.5%) |
| 10 × 1024 | 0.5.0 → 0.6.0 | 3,965 → 3,071 (-22.5%) | 6,281 → 5,166 (-17.8%) | 1,864 → 1,556 (-16.5%) | 1,828 → 1,504 (-17.7%) |
| 40 × 1024 | off → auto | 3,961 → 2,759 (-30.4%) | 6,391 → 4,780 (-25.2%) | 1,907 → 1,545 (-19.0%) | 1,871 → 1,540 (-17.7%) |
| 300 × 1024 | 48 MiB → auto | 3,260 → 2,894 (-11.2%) | 5,333 → 4,970 (-6.8%) | 1,545 → 1,609 (+4.1%) | 1,541 → 1,603 (+4.0%) |

The process working set uses the Windows high-water mark. Private
commit and dedicated GPU peaks are sampled. There were 1,515 usable
GPU readings across the 20 launches, filtered by the game process and
CUDA adapter. One WMI query took about five seconds in the first
300-set automatic run, leaving a 6.16 s gap. Both automatic runs
reached 1,609 MiB. A short peak between readings can still be missed.

The ten-set tests are below the automatic streaming threshold. The
changes include the cost of the renderer itself and the handling of
normal and specular maps. At 128 px, dedicated GPU memory increased
in both orders. At 512 px, one pair saved 1.52% and the other cost
0.88%. At 1024 px, both pairs saved 16.53%. The two new 1024 px
working sets differed by about 774 MiB. Avoid using a single launch
to predict the memory cost of another pack.

The last two rows hold 0.6.0 fixed. The 40-set pack had 39 eligible
sprites. Disabling the detail pool required an 8192 × 8192 base
atlas. Automatic selection used a 2048 × 1024 base with 20 full-size
slots. The 300-set pack had 299 eligible sprites and a 4096 × 2048
base. Raising the extra row budget from 48 MiB to 240 MiB raised
capacity from four to twenty 1024 px tiles and measured dedicated
memory by 64 MiB. The capacity covers extra atlas rows. Actual memory
depends on active colour, normal and specular pages. A scene can
retain some tiles at base resolution.

### Live water, leaves and panel reuse

The [paired replay tool](../tools/bench/paired_live.py) presented the same
captured scenes to both releases. Each run used 960 × 540 internal
resolution, 1920 × 1080 output, DLSS Ray Reconstruction, RGB transport and
five bounces. The scene clock runs in both views. The second view also
moves the camera. Each test recorded 258 calls, with the first 86 used
for warmup. The table gives the arithmetic mean of two GPU frame-time
medians per version, in A B B A order. A was 0.5.0 and B was 0.6.0.
The second pair reversed the order of the scenes. Game ticks, display
refresh and window composition are outside the timed call.

| Capture | Fixed p50 (ms) A → B | Change | Moving p50 (ms) A → B | Change |
| --- | ---: | ---: | ---: | ---: |
| shelf | 24.35 → 21.04 | −13.6% | 23.00 → 19.87 | −13.6% |
| above | 23.75 → 17.98 | −24.3% | 24.69 → 18.04 | −27.0% |
| pane | 30.47 → 24.85 | −18.5% | 31.65 → 25.28 | −20.1% |
| pier | 17.93 → 16.08 | −10.3% | 16.57 → 15.05 | −9.2% |
| harbour | 15.85 → 15.00 | −5.3% | 15.71 → 14.87 | −5.4% |
| cabin | 26.63 → 21.18 | −20.5% | 24.83 → 22.89 | −7.8% |
| shade | 21.88 → 21.49 | −1.8% | 22.71 → 22.78 | +0.3% |
| bough | 21.07 → 18.93 | −10.1% | 20.71 → 18.78 | −9.3% |
| crown | 18.73 → 16.41 | −12.4% | 17.58 → 17.10 | −2.7% |
| frond | 14.72 → 13.66 | −7.2% | 14.55 → 13.09 | −10.0% |
| canopy | 23.11 → 23.35 | +1.0% | 23.00 → 23.53 | +2.3% |

The individual pier pairs changed by +0.7% and −19.9% with the camera
fixed. The canopy pairs changed by +7.5% and −4.8% fixed, and +9.4%
and −4.1% moving. The sign changed in each of these cases. Treat the
means as observations on this machine. The separate spectral mode
series stopped before completion and is excluded. These measurements
do not establish the relative noise of offline photos.

The next comparison uses the same 0.6.0 binary on both sides. Only
panel instancing changes. The byte counts cover retained geometry
buffers and acceleration structures. Textures, temporary build
storage and the rest of the process are separate.

| Capture | Instances | Shared faces | Templates | Geometry MiB off → on | GPU p50 change |
| --- | ---: | ---: | ---: | ---: | ---: |
| L1 | 2,680 | 93,800 | 157 | 73.82 → 62.79 | +1.2% |
| Nlo | 2,680 | 93,800 | 157 | 73.82 → 62.79 | +2.5% |
| N8 | 2,653 | 92,855 | 48 | 72.81 → 61.28 | −9.7% |
| N6 | 2,653 | 92,855 | 48 | 72.81 → 61.28 | −0.1% |
| frond | 892 | 7,136 | 2 | 28.53 → 27.85 | −6.2% |

Across two launches with different [Kiln glazes](../examples/kiln/README.md),
the captured colour, normal and specular textures matched all 3,145,728
RGBA words of the corresponding 1024 px resource pack per launch.
The second launch also enabled the Celadon extension. These checks
cover data transfer into the game. Use the fixed-light glaze study
for visual comparisons.
