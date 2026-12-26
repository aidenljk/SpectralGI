# Showcase scenes (headless)

For *After dusk* and the English and Chinese editions of *How light travels*, see the
[final edit and measurement inputs](../../../docs/validation.md#earlier-film-masters). `films.py`, `plates.py` and
`score.py` share a 24 fps clock. The old `edit-promo.py` cut is not the one on the site.

Run Showcase from the checkout root or set `-Drepo=<checkout>`. It looks for
`java/client.jar` under `.deps` and writes to the sibling `../data` directory.
Use `SPECTRALGI_DEPS` and `SPECTRALGI_DATA` to select other locations.
`-Ddeps=...` and `-Ddata=...` take precedence over the environment.

Scenes for the promo videos, modelled in code and baked without starting the game. The pipeline:

1. **Model**: `Scenes.java` builds each scene as a block map (`Voxel`: `set` / `fill` / `ellipsoid` / `cylinder`,
   block states written as in commands, e.g. `oak_stairs[facing=east,half=top]`). Each scene (`Def`) also sets the
   sun / moon, sky, exposure, biome tints, offline-job overrides (fog, water) and its camera shots.
2. **Bake**: `Baker.java` turns the blocks into SpectralGI section quads with the vanilla block models of
   `client.jar` (block states, multipart, element rotation, UV lock, face culling, fluids, pane / fence / wall
   connections, biome tints) and the material words of `Materials`. Atlases (block textures and the generated PBR
   maps) come from a scene the game captured (`data/scenes/promo1/rec-overview/base.sgscene`), so every vanilla
   block texture is available. A baked command file matches the game's own capture quad for quad
   (`Showcase.java compare`).
3. **Camera**: `Track.java` writes Cinema keyframe tracks (`time x y z yaw pitch fov`, Catmull-Rom) as dense keys of
   parametric moves: `move`, `moveLooking` (camera and target both moving), `orbit`, or any `path` with easing.
4. **Build**: `Showcase.java build <scene|a,b|all>` writes one Cinema recording per shot in
   `<data>/scenes/showcase/<scene>-<shot>/`: `base.sgscene`, `track.txt`, `shot.job` (the video job plus the
   scene's overrides) and `stills/tNN.sgscene` (start, middle, end of the move).
5. **Check**: `preview.ps1 -Shot <scene-shot>` renders the stills (OIDN, 15 s, 640x360) into `preview/sheet.png`;
   `render-shot.ps1 -Shot <scene-shot> -Preview` renders the whole move as a small Ray Reconstruction clip.
6. **Render**: `render-shot.ps1 -Shot <scene-shot>[,<scene-shot>...]` (or `-Shot all`) renders the final clips
   (2560x1440, DLAA) with the shot's `frame-seconds.txt` (per scene in `Scenes.java`, `-Seconds` overrides it),
   resumable, into `<data>/promo/showcase/<shot>/`. The budget is time per frame: a faster GPU gets more samples.

```powershell
. ..\..\Env.ps1
& $SgiJava -Xmx12g -cp $SgiJar Showcase.java build all
powershell -NoProfile -ExecutionPolicy Bypass -File preview.ps1 -Shot lagoon-reef
powershell -NoProfile -ExecutionPolicy Bypass -File render-shot.ps1 -Shot lagoon-reef -Preview
powershell -NoProfile -ExecutionPolicy Bypass -File render-shot.ps1 -Shot cathedral-nave,lagoon-reef,lagoon-aerial
```

The large scenes need a big heap (`-Xmx12g`: the lagoon has 7.3 M blocks). Baking takes a second or two; the
`client.jar` is found under `<deps>/java/` (`-Ddeps=`).

## Scenes and shots

| Scene | Shot | Move | Shows | s / frame |
|---|---|---|---|---|
| cathedral | nave | push down the nave towards the apse (8 s) | sun shafts in fog, stained-glass light on the floor, rose window | 32 |
| lagoon | reef | under water, gliding along the reef ring (8 s) | caustics, light shafts in water, coral | 48 |
| lagoon | aerial | descending towards the island (8 s) | turquoise shallows, refraction, sky | 16 |
| harbor | glide | low over the water towards the lighthouse (8 s) | moonlight on water, lantern reflections | 16 |
| harbor | village | rising from the pier head, looking back at the village (8 s) | lit windows, many small lights | 16 |
| grotto | push | through an ice tunnel into a lava cavern (10 s) | froglights, ice, lava light, sun through the roof | 64 |
| sakura | stream | from the floor of a pool (two lanterns in the water) up through the surface, upstream under cherry blossoms (10 s) | caustics, refraction and in-water scattering, side-lit shafts in a mist on the water, translucent blossoms | 32 |

All six final clips: 1206 frames, about 11 h of rendering at these budgets (on any GPU: the budget is time; a
faster GPU gives cleaner frames). The budgets are 16x a 640x360 preview budget that looked clean under RR:
harbour and aerial at 1 s, grotto at 4 s (1 s sparkled: an interior lit indirectly).

The promo cut (`edit-promo.py`, "When light takes shape") uses cathedral-nave, sakura-stream, harbor-glide,
harbor-village and grotto-push; the lagoon shots were dropped (flat daylight). The final renders on rented 4070 SUPERs
used far larger budgets than the table: cathedral 256 s, harbour 256 s (128 s left the night shots noisy), grotto
512 s, sakura 480 s per 2560x1440 frame.

Lessons from the sakura scene: cherry (and azalea) leaves are untinted although their model has tint indices (Baker);
a still whose camera is under water needs the water's medium in the snapshot (`Showcase.build` sets it; Cinema finds
it per frame); under water, the sun's glints through the wavy surface sparkle at video budgets wherever they are in
view, so the sun stands to the side of the camera there; mist lit from the front glares white, side light keeps the
shafts readable.

### Checking an archived underwater still

Older lagoon stills can contain an air camera below the water. In the reef
test an exposure of 0.32 gave an almost black frame. Run the commands from
a scratch directory with the current jar and keep the old scene intact.

```powershell
$cli = @('--enable-native-access=ALL-UNNAMED', '-cp', $jar, 'dev.spectralgi.Headless')
java @cli inspect $still --camera-medium probe
java @cli bake $still reef-fixed.sgscene --camera-medium probe
java @cli inspect reef-fixed.sgscene --camera-medium probe
```

Check the world position first, especially beside a wall or at the waterline.
At the three original camera keys for `lagoon-reef`, the geometry returned
`0x43d5ee03`. For a one-off photo, the same `--camera-medium probe` option
can be passed directly to `photo`. A stills plan accepts `"camera-medium": "probe"`
in the shot's `options`. Other shots keep their recorded medium.

## Adding a scene

Write a `static Def name()` in `Scenes.java`, add it to `names()` and `build()`, put its shots in `d.shots`, then
`build` and `preview`. Conventions: yaw 0 looks to +z, 90 to -x; pitch > 0 looks down; `sunFrom(azimuth,
elevation)` gives the direction to the sun (azimuth from +z, 90 = from -x). Night scenes set `daylight = 0`,
`moon = 1` and `toSun` opposite the moon. Avoid light sources behind clear glass / ice / under water: the light that
reaches the scene only through refraction is caustic and stays noisy at video sample counts. The same holds for sun
light through glass into fog (a volume caustic): keep fog lit through open windows. Check the motion with
`render-shot.ps1 -Preview` before a final render: it shows flicker and noise as the final frames will (1 s per
frame at 640x360 is about the per-pixel budget of 16 s per frame at 2560x1440).

## Rendering on rented Linux GPUs

The offline renderer also builds headless on Linux (`tools/build-linux.sh <out> <optix include> <jdk> [dlss sdk]`:
`libspectralgi.so` from host.cpp + offline.cpp through `native/platform.h`, `libngxbridge.so` with the Linux DLSS SDK;
the device code is the jar's). Layout on a host (`SGI`, default `/opt/sgi`): `jdk/`, `ffmpeg`, `native/` (the two
libraries, `libnvidia-ngx-dlssd.so.*`, the OIDN and TBB libraries), `src/` (jar, `tools/promo`), `scenes/showcase/<shot>/`.
The shot, still and encoding scripts expect `src/spectralgi-0.5.0.jar`. Set `SGI_JAR` to an absolute path
to render with a different build.

- `render-shot.sh <shot> <seconds per frame> [frames] [w] [h]`: raw frames (resumable) -> `encode-shot.sh`
  (RR DLAA -> crf 12 and crf 4 4:4:4 videos, then the AOV dumps are deleted).
  The renderer writes AOVs and any weather or star companions directly. It checks
  `frames.index` before resuming. Use a fresh folder for older unindexed takes.
  `FIRST=n` and `[frames]` select a zero-based range with exclusive end.
  `RENDER_ONLY=1` stops before RR, `OUT=` sets the work folder. To split a shot
  across GPUs, give each process a separate folder. The parts' frame files can be
  moved into one folder, then `encode-shot.sh`. `encode-shot.sh` also writes the RR frames as half-float OpenEXR
  (ZIP; linear radiance x the shot's exposure, before the display curve) to `$SGI/exr/<shot>/` (+ `FINAL`) for grading.
- `rrlive.sh <shot> <aov dir> <first> <count> [gpu]`: RR of one render part while it renders (`RrDenoise -Dfollow`),
  EXR frames to `$SGI/exr-live/<shot>/` so they can be downloaded as they appear (a part starts a fresh RR history;
  the full-sequence pass replaces them). `vast/fetch-exr.py <hosts> <dest>` downloads them (final over live) over 4
  tar streams per host, each killed after 120 s without data and retried; the shots seen FINAL are kept in its state
  file, so a host can be destroyed once its frames are down. `rrfinal.sh <shot> <first> <count> <part>...`: the final
  RR of the parts of a split shot that rendered on one host (one history across them).
- `Grade.java <exr dir> [first] [count]` (local, CPU): exposure / white balance / contrast / saturation / lift /
  vignette, then the renderer's display curve -> rgb48le on stdout for ffmpeg; `-Dpng=` grades one frame to a PNG.
- `grade-promo.py clips <exr root> <clip dir> [ffmpeg] [shot...]` (local): Grade.java -> ProRes 422 HQ clip per shot
  (`<shot>.mov`, 10-bit, BT.709 tags), with each shot's grade in `GRADES` and the frames in `REPAIR` replaced by the
  mean of their neighbours (a first frame of a fresh RR history at a host seam); `grade-promo.py still ...` grades one
  frame.
- The promo edit (local, CPU, Java only): `edit-promo.py <clip dir> <work dir> <final dir> [ffmpeg] [--skip-render]`
  runs `Music.java` (the soundtrack, synthesised: 120 BPM D minor, no samples or third-party music; `-Dstats=true`
  prints each bus's level per section), then `Promo.java` (the picture in linear light: light-line intro, slit reveal,
  prism wipe, zoom flash, light-first dissolve, line flash into the grotto, lower-third captions, and the last grotto
  frames breaking into ~110k light particles that swirl into the SpectralGI wordmark, letter by letter, locking at 50 s
  on the music's impact), then two-pass H.264 at 40 Mbit/s with AAC 320k, BT.709 tags, and a small 1080p copy.
  The timeline is in frames at 24 fps and one beat is 12 frames, so the constants at the top of Promo.java and the
  section times in Music.java move together. `Promo.java ... -Dscale=0.5 -Dpng=f,f,... -Dlangs=zh` renders single
  frames to PNG for review (~1 s per frame at half size); a full render writes both language masters (ProRes) in one
  pass. Fonts are Windows system fonts (Century Gothic wordmark, Microsoft YaHei UI, Bahnschrift, Segoe UI).
- `render-stills.sh <seconds> <w> <h> <shot>...`: the final stills (OIDN) into `out/stills/`.
- Run Java with `-Xss16m` (NGX initialisation overflows the default 1 MB thread stack: SIGSEGV in
  `NVSDK_NGX_CUDA_Init`) and `LD_LIBRARY_PATH=$SGI/native` (OIDN finds its core / device libraries); the scripts do.
- A host's first run compiles the 16 MB offline module (OptiX tasks on all cores: ~8 min on a 24-core Xeon); the
  OptiX disk cache serves the later runs. Disk: an AOV dump is ~250 MB per 1440p frame (the scripts delete the raw
  EXRs while rendering).

`vast/vast.py` (offers / rent / info / destroy / credit; API key from `VAST_API_KEY`) and `vast/watch.sh` (polls the
hosts listed in an uncommitted `hosts.txt`, exits on a new milestone in `out/queue.log` or an encoded shot) drive the
rented hosts; `merge.sh` joins a shot rendered in parts. Host addresses and keys never go into the repository.
