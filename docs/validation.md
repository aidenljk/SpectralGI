# Adaptive rendering and underwater validation

Development build, 12 December 2026. The measurements below use the Windows OptiX backend on an RTX 5060 Laptop GPU. The public release jar predates these changes.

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
| Off | 22 s | 2 | 0.13995 | 0.02798 | −0.38% |
| On | 18 s | 1 | 0.39566 | 0.06384 | +0.58% |

Raw 480 × 270 linear RGB, strict transport, volumes enabled, no denoising or manifold sampling. The reduction of 80.0% and 83.9% measures variation between seeds. The view and first pair were used for tuning. The change combines the beam, photon floor and starting radius. A common bias cancels in the difference. Regional luminance shifts on a 4 × 3 grid ranged from −3.3% to +0.9% and −1.5% to +4.6% respectively. No general speedup follows.

## Checks and limits

`AdaptiveTest` now defaults to an independent reference seed. Previously the PT candidate could share its entire sample prefix with the reference. For a reproducible reference workload, run the following from an empty directory with absolute jar and repository paths, once with each control setting.

```powershell
foreach ($mask in 0,16) {
    $env:SPECTRALGI_PTC_OFF = "$mask"
    java --enable-native-access=ALL-UNNAMED -cp $jar "-Dscene=pool" "-Dunder=true" "-Druns=PT,AC,GPT" "-DrefBatches=30000" "-Dms=6500" "$repo/tests/AdaptiveTest.java"
}
Remove-Item Env:SPECTRALGI_PTC_OFF
```

The synthetic pool looks down at a nearby floor. Its 120000-sample PT reference remains noisy. With the beam, consistent Adaptive completed 343 iterations against 885 for the control. Relative MSE against this reference was 7.809 and 7.821 respectively, using the test's luminance statistic. The means of all three channels were within 0.7% of the reference. The extra work brought little benefit in this view. Investigate a pilot measuring the visible water length and uncertainty before increasing the light floor in short views. The pool and reef statistics have different definitions.

The production OptiX optics checks passed. Checkpoint testing resumed twice and finished at 680 samples. Review3Test used a film shift of (+0.3, −0.2) pixels. The largest observed channel discrepancy versus PT was 1.12% in the red channel of an underwater MLT case. These are finite runs. ReconTest and SplitTest also ran as smoke checks. See the [beam checks](https://github.com/aidenljk/PRISM/blob/main/bench/beam_check.py) for an independent geometry and sampling test.

## Real-time preset

The game preset uses GPU frame time, separately from offline estimator selection. Six warm-up frames are ignored. Twelve consecutive measurements above 135% of budget can trigger a downgrade after half a second. A change of DLSS resolution still waits at least two seconds under sustained overload. Ordinary decisions require 45 frames and three seconds. Upgrades retain 15% headroom and a 30-second block on a failed level.

```powershell
javac -d $out "$repo/src/main/java/dev/spectralgi/FrameBudget.java" "$repo/tests/FrameBudgetTest.java"
java -cp $out dev.spectralgi.FrameBudgetTest
```

The deterministic controller test stepped down at 540 ms for a 30 ms input and 15 ms budget. It covers resize cooldown, invalid samples, a single stall and upgrade blocking. Game FPS, DLSS history resets and frame pacing still need a live traversal.

## Film masters

Use Python 3, NumPy and FFmpeg with libass and libx264. The design uses Segoe UI, Georgia, Consolas and Microsoft YaHei UI. Supply graded 24 fps ProRes files named harbor-glide.mov, harbor-village.mov, cathedral-nave.mov, grotto-push.mov and sakura-stream.mov. The edit assumes a repaired frame 154 in the stream clip. The cuts skip the stream surface jump in both films. The showcase also cuts around grotto occlusions. The walkthrough uses diagrams over prior footage. It is illustrative and is separate from the reef experiment.

```powershell
foreach ($cut in 'film','zh','en') {
    python "$repo/tools/promo/showcase/films.py" $clips $out $cut
}
```

The script synthesizes the score and writes titles and a stereo master alongside each MP4. The default is 2560 × 1440 at 24 fps. The showcase runs 32 seconds and each walkthrough runs 44 seconds.
