# SpectralGI player manual

SpectralGI 0.6.0 · [manual.zh-CN.md](manual.zh-CN.md)

SpectralGI path-traces Minecraft in two ways. While you play, a real-time renderer replaces the game's lighting
frame by frame. For photos and films, the offline renderer collects samples of a captured scene until a
stopping condition is met. Reflections and caustics may need many samples. The interface follows the game
language (English, 简体中文).

## 1. Requirements and installation

- Windows 10 / 11 (64-bit), an NVIDIA RTX graphics card (RTX 20 series or newer, 8 GB recommended) with a current driver.
- Minecraft Java Edition 1.21.1 with Fabric Loader 0.16 or newer and Java 21 or newer. Fabric API is not required.
- Put `spectralgi-0.6.0.jar` in the instance's `mods` folder. Move older SpectralGI jars out of
  that folder before starting the game. Leave Iris and OptiFine out.
- Sodium is optional. The experimental terrain adapter accepts the 1.21.1 builds of **0.6.13** and **0.8.15**.
  With another version, the game keeps its normal renderer. To diagnose missing geometry, try the same
  location with only SpectralGI installed.

After an installation or a driver update, the first use of each GPU integrator can take several minutes.
The driver caches compiled programs. Unused offline integrators can stay unloaded.
You can explore the world with the normal game renderer while live shaders compile.
Path tracing resumes automatically. Enabling continuous wavelengths or loading a
material pack can trigger another compile. Around water and glass the renderer
continues tracing all wavelengths while a [transmission optimization](live-spectrum.md) loads.

You can [warm up the live programs](testing.md#warming-the-live-programs)
before opening Minecraft. Use the same driver and graphics pack.
The warmup renders a tiny sky and checks the result without touching a save.
To prepare an offline photograph, [probe the captured scene](testing.md#warming-an-offline-shot)
using the integrator and graphics program you plan to use for the final image.

## 2. Keys

| Key | Action |
| --- | --- |
| F8 | Toggle path tracing. It is on by default. |
| F7 | Settings |
| F9 | Take a photo: capture the scene for the offline renderer |
| F10 | Start / stop recording a camera path for a film |

## 3. Real-time settings (F7)

**Picture preset** chooses a sensible combination of everything below. *Balanced* is the default; *Performance*
shortens the light paths and uses the neural cache; *Quality* and *Cinematic* add bounces and resolution;
*Adaptive* watches GPU time. In open daylight it favours resolution, while indoors, in caves, at night and under
water it favours longer paths. Changing a preset-controlled option such as bounces switches to *Custom*.
Exposure and haze can be adjusted without leaving the preset.

| Option | Meaning |
| --- | --- |
| Denoiser | *DLSS RR* (DLSS Ray Reconstruction: denoising and upscaling in one step, the default), *OptiX* (denoising at the internal resolution, with a separate resolution budget), *Off* (the raw path-traced samples). If DLSS cannot start, OptiX is used. |
| DLSS mode | *Auto* follows the frame-time budget; *Performance* ... *Quality* fix the internal resolution; *DLAA* renders at the native resolution. |
| Bounces | Scattering vertices per light path (2 to 12). More bounces brighten interiors lit by indirect light and cost time. |
| Global illumination | Indirect light. Off: direct light only. |
| Water caustics | Light focused by the water surface onto the ground below it. |
| Glass dispersion | Glass splits white light into colours (rainbow edges at glass blocks and panes). |
| Haze | Scattering in the air: light shafts through windows and leaves. |
| Exposure | Click for +0.25 EV or Shift-click for -0.25 EV. This also adjusts a locked exposure. |
| Reference mode | Holds the sky and weather steady and averages path samples without a denoiser. |
| Neural cache (exp.) | A small neural network learns the indirect light of the scene and ends the paths early. Experimental. |
| Shader pack | Runs the post-processing of an OptiFine / Iris shader pack on the path-traced frame (section 7). |

Keep the camera and scene still in Reference mode. Changing EV or locking
exposure retains the samples for an unchanged scene. Moving the camera,
editing the lighting or changing worlds starts a new accumulation.
A pack with its own exposure control may also change the lighting.
Switch Reference off and on to capture a later moment of weather.
The reference image holds its internal width at the smaller of `maxWidth`
and the window width times `scale`. Automatic resizing resumes in live mode.

**More...** holds the options most players never need:

| Option | Meaning |
| --- | --- |
| ReSTIR direct light / ReSTIR GI | Reuse of light samples between neighbouring pixels and frames; much less noise from many lamps and from indirect light. |
| Entities | Lighting only, Boats (default), Player, All, or Off. Participating entities cast shadows, appear in reflections and can carry a light. Boats traces the whole hull across the waterline. |
| First-person body shadow | Your own body casts a shadow. |
| Light look (bloom / night) | Strong light blooms softly, dim places lose colour towards a cool grey. |
| Far field lighting | Terrain beyond the traced distance is drawn by the game and re-lit to match the traced part. |
| Sun path tilt | Tilts the sun's path towards the south, so noon light is not exactly vertical (0° = vanilla). |
| Traced distance | Chunks around you that are path traced: *auto* follows the render distance up to a cap. |
| Bounces beyond 5 chunks | Path length for distant terrain. |
| Shader pack look | Strength of the shader pack's look (section 7). |
| Daylight fade | A gentle distance fade with Light look. Default 7%; try 4% for stronger contrast. It switches off with physical haze or under water. |
| Exposure lock | Wait for the brightness to settle, then lock the current multiplier for a pan. Switch it off to resume metering. |

**Forests.** Start with DLSS RR, traced distance *Auto*, haze off and exposure at 0 EV. A short manual trace
can leave treetops to the game's rasterizer. Daylight fade controls the display look. For clear-air scattering use **Terrain & light → Aerial perspective**. For visible shafts try 0.001 or 0.002. Unlock exposure when moving between open sun and deep shade.

### Weather and water

Open **F7 → More... → Weather and water**. The tabs are **Sky**, **Weather**,
**Water & PBR** and **Terrain & light**.
Clicking an option cycles its values. Close with **Done** to
save. One block represents one metre. Changes affect play and new captures. A photo remembers its weather.

- **Clouds.** In **Weather**, try a cloud base at world height 192, thickness 62 and cover 0.43.
  Set the [droplet radius](daylight.md#sunlight-in-clouds) to 10 µm. Point the camera near
  the sun behind thin clouds and lower the exposure. Compare 6 and 14 µm to see the corona
  narrow. Look down on a sunlit cloud with the sun behind the camera to see backscattering
  around the antisolar point. Zero restores the original lighting. **Sky** controls turbidity.
  The cloud layer speeds up in a storm. Set wind speed to zero and leave **Cloud growth**
  on to watch billows rise and change shape. Turn it off to keep a fixed shape in moving air.
- **Valley fog.** In **Sky**, start with **Height fog** at 0.008, base Y 64, falloff 4
  and anisotropy 0.65 near sea level. Backlight a line of trees or place a lantern just above
  the water. A larger falloff fills more of the valley. Lower anisotropy makes a lamp
  easier to see from the side. Zero density clears the layer. Uniform haze is separate.
  For a still, **Scene** keeps the recorded fog. A positive density replaces it.

- **Local mist.** To add a thin patch above water at (4, 63, 9), use
  `--fog-volumes "4,63.5,9,2.4,.9,1.6,.08"` on a captured scene. Replace the
  first three numbers with your centre. The next three are radii in blocks
  and the last controls density. Use `--fog-volumes off` to clear the patches.
  For a moving source see [Spring Mist](../examples/spring-mist/SpringMist.java).

- **Bubbles below water.** In **Water & PBR**, leave **Wind waves** on and set **Fall bubbles**
  to 1 for a waterfall or **Wake bubbles** to 1 for a passing boat. Keep
  **Whitewater** or **Wakes** enabled respectively. Look sideways
  through the top two blocks of water. Both effects default to zero.
  Use `--bubbles 1,0` on the same snapshot to isolate the waterfall.
  To place a cloud of your own, try `--bubble-volumes "4,61,9,1,.6,1,.8"`
  with the centre inside water. See [air in water](extensions.md#air-in-water).

- **Ice halos.** Keep volumetric clouds on. In **Weather**, set **Smooth ice** to 50% or
  100% and use a wide view with thin cloud between the camera and the sun or full moon.
  Look for a reddish inner edge about 22° from the light, sometimes only along a patch of cloud.
  At 0% the layer is rough ice. Choose **Off** to use your liquid droplet radius again.
- **Night sky.** Leave **HYG catalogue** on for [real constellations](daylight.md#starlight).
  Try a clear night with Starlight at 1 and Aurora at 0. Turn the catalogue off to use the
  procedural stars from older captures. Set Starlight to 0 to hide either star field.
  **Lunar phases** follows the [world's calendar](daylight.md#lunar-phases). Try a
  narrow field of view to see the craters at the terminator. The light look
  uses a shorter exposure for the visible disc. Turn the look off and use
  low fixed exposure to inspect the original signal.
  A new moon has no direct beam. Turn the option off to use the old uniform disc.
  **Moon diameter** starts at 3.2° in a fresh game. A centred full moon spans
  43 pixels on a 1080-line image at 70° vertical field of view. Choose 5.72°
  for the width of the bright part of the vanilla sprite (77 pixels) or 1.25° for the previous
  framing (about 17 pixels), or 0.52° for the view from Earth (7 pixels).
  Recordings retain their original angles.
  Changing the angle spreads the same direct moonlight across the disc. Larger settings
  soften shadows and broaden reflections on water. The [projection calculator](moon.zh-CN.html)
  (Chinese, works offline) compares angle in the scene, projected area and angle at the eye.
  On a full-screen 27-inch 16:9 monitor viewed from 60 cm at 70° vertical field of view,
  the 3.2° disc covers 13.4 mm in the centre and subtends 1.28° at the eye. The 0.52° option
  gives 2.18 mm and 0.208° on the same screen.
  The catalogue includes the diffuse Milky Way. Try a new moon and face
  away from artificial lights. **Light look** keeps faint ground detail visible
  on a monitor. Switch it off for a [comparison](reconstruction.md#dark-adaptation).
- **High sun.** Compare a sunlit white wall with **Daylight white balance** on and off.
  The adjustment fades near sunrise and sunset. It affects the display and developed PNGs.
  The linear film and EXR keep the original colour.
- **Torches.** Stock torches and soul torches have a faceted flame above a reflective handle.
  A custom texture, PBR map or block model can keep the original geometry. To use the original
  model for all torches, start the game with `-Dspectralgi.torchFlame=false`. This changes new
  captures. A saved scene retains its original mesh.
- **Storms.** During storms, snow, rain and dry air can share one view. The game samples the nearby biomes
  every four blocks, including changes in elevation. A short blend joins neighbouring regions.
  Precipitation controls visible streaks and flakes. Wet surfaces darken and reflect light, then dry gradually.
  Water films [drain from raised edges](daylight.md#drainage-on-wet-blocks) and collect on lower steps.
  The game option to hide lightning flashes is respected. The effect follows game weather and leaves
  world simulation alone.
- **Surface snow.** Under **Terrain & light**, toggle the fine snow that settles on open ground
  and catches on the upper leaves of a tree. Wind can carry some powder just under a high roof.
  The game's snow blocks stay in place. On a captured scene, compare
  `--snow-coating 1.2,80` with `--snow-coating 1.2,440` at the same exposure. The first number is mm
  of water equivalent and the second is grain radius in µm. Larger grains let more of the
  underlying material show through. Use `--snow-coating off` to remove the coating.
  A saved biome map limits the effect to snowy regions.

- **Rainbows.** Stand with the low sun behind you as the rain starts or clears. The primary
  bow lies about 42° from the point opposite the sun. The fainter secondary bow has the opposite
  colour order. Dense cloud shadow, snow, a high sun or a replacement HDRI can hide both.
  The rain shutter controls streak length in milliseconds independently of the bow. Try 4 ms
  for distinct drops or 25 ms for longer streaks. In an offline render the bow is part of the
  scene lighting. The separate weather layer contains streaks and snow.
- **Wind spectrum.** Wind speed, direction and wave height drive [three scales of waves](water.md).
  The free surface moves with the same phases in the camera, refracted rays and light paths.
  Turn off the spectrum to use the older analytic wave trains. At zero wind the Fourier field
  is still. Rain, impacts and waterfalls have their own motion.
- **Whitecaps.** Try 14 m/s in open water to see [foam on breaking crests](water.md#breaking-crests).
  Start with wave height 1 and whitecaps 1. Set whitecaps to 0 to keep the waves clear.
  Sheltered pools can remain still in the same weather.
- **Water.** Interactions track one moving boat within 24 blocks. Its [wake](water.md#moving-hulls)
  spreads after a turn or stop and reflects off banks. Other entities can make splashes.
  On flat source water the default 8×8 mesh moves geometry within roughly 16 blocks.
  For close-ups, 16×16 extends this to about 24 blocks and uses more memory. Off keeps the game mesh
  and still shades the ripples. Wave height is limited near shorelines. Collision stays in Minecraft.
- **High-resolution packs.** [Texture streaming](materials.md#large-block-packs) keeps 128 px
  textures at their original size. With large collections the renderer loads full 256, 512 and
  1024 px block textures near the camera. Vanilla rendering uses the smaller version too.
  To reduce the default 240 MiB pool, try `-Dspectralgi.detailPoolMiB=96`.
  If space is tight, the camera favours nearby surfaces in view. Zooming
  in extends the default range. A positive budget too small for a full row
  leaves the eligible sprites at 128 px. Zero restores the original atlas
  sizes, so a very large pack can exceed the atlas limit. Use `-Dspectralgi.detailRadius=64` for a fixed
  range of 64 blocks. The game stages large uploads over several frames, targeting
  900 microseconds of CPU time per frame. Set `-Dspectralgi.detailUploadMicros=0`
  to submit each texture in one piece. Restart the game after changing these JVM options.
- **Materials.** LabPBR supplies metal IDs, roughness, porosity and scattering. Subsurface controls local
  diffusion on suitable materials, including snow. Highlight roll-off works with Light look.
  **Glass and ice finish** reads smoothness from the red channel of the specular map. Clear vanilla
  glass stays polished. Compare ice with frosted ice through a window. The latter may melt during
  the shot. Turning the setting off restores smooth interfaces. A graphics pack can override the finish.
- **Backlit leaves.** With fancy leaves, look up through an oak, a birch and a spruce.
  [Paired measurements](materials.md#backlit-leaves) colour the light that passes through each
  leaf. The front keeps the biome tint. A resource pack's specular map takes priority.
- **Rough diffuse.** Sand, dirt and stone return more light toward the source.
  Look along a slope with the sun behind you to see the change. This setting
  keeps the Minecraft texels and reads the same roughness as the specular layer.
  On [diffusing blocks](materials.md#retaining-the-dielectric-reflection),
  reflections stay on the surface as light spreads underneath.
  On newly captured planks and stripped logs it also enables [wood grain](materials.md#wood-grain).
  Move across a sunlit floor to see the directional sheen. The end grain stays matte.
- **Waterfalls.** Enable wind waves and whitewater for the impact layer. Splash droplets and waterfall
  mist have independent switches. Disable the droplets to reduce geometry near falls.
- **Preserve hue.** Keep the colour of saturated lights and the gradation of turquoise water as
  [the display](colour.md#display-transform) compresses highlights. This also applies to photos and
  movies with Light look off. Raw EXRs and old recordings keep their original behaviour.
- **Live spectrum.** Use this to preview wavelength effects at a higher rendering cost. ReSTIR and
  the neural cache are bypassed on this path. A spectral pack may turn it on automatically.
  To match the live budget in a headless preview, use
  `--sampling balanced --bounces 5 --dispersion on`. The default preview
  uses RGB. Selecting `--sampling full` alone now activates spectral tracing.
  For a new capture, `--look captured` also replays its exposure, terrain fog and
  [game display settings](live-spectrum.md#replaying-the-game-display). Use `--fog 0` to remove the terrain fade.
- **Path sampling.** With live spectrum enabled, choose **Full** for
  cleaner indirect light or **Fast** for movement. **Balanced** is the
  default. All three trace four wavelengths. Reference, photo and cinema
  ignore this control. A pack with its own `roulette` stage takes priority.
- **Graphics pack folder.** Place one [graphics pack](extensions.md) named `graphics.sgi` there.
  Changes reload while tracing. A parse error leaves the last good pack active. Check the game log for details.
  Use [Headless pack](extensions.md#combining-packs) to check, combine and export multiple effects.
  The compiled program's `graphics_sha256` and its stages appear in the photo report.

- **Off-screen meshing.** A window or a pool can reflect a hill behind the camera. **Surface**
  (default) prepares nearby sections, surface layers and sections near eye level, even behind you.
  **Full** adds underground layers and prepares a larger box for photos, up to 16 sections above
  and below the eye and 16 chunks across each side of the camera, within the client view distance.
  It leaves the live tracing radius unchanged. After a teleport let the geometry settle before
  pressing F9. **Off** stops new background work and keeps the meshes the game has already built.
- **Far terrain.** Cache received surface data for this session, up to 64 chunks by default
  (maximum 96). Distant land and water use coarser meshes, including in reflections. The
  display can only extend where the client has data. Set the radius to Off to disable this
  outer layer. Tracing range and the game's view distance remain separate controls.
- **Read local terrain.** Optional, off by default. In a single-player Overworld this reads
  existing surface heights, block palettes, ocean floors and biomes from the world's region
  files. It never generates chunks or writes terrain. Server updates take priority. Distant
  heights approximate trees, roofs and columns of water. Missing or incompatible data leaves gaps.
- **Aerial perspective.** Calculate [clear-air transmission and scattering](daylight.md)
  between the camera and an object. The procedural sky supplies the atmosphere. A replacement
  sky, an underwater camera or homogeneous haze can take over this part of the light path.
  Set **Daylight fade** to zero for a comparison without the display effect.
- **Photo horizon.** Store the surrounding cached surfaces in the next photo. This can make
  a high-altitude shot more complete. Give the cache time to fill before pressing F9.
  The photo records the continuous terrain range in 24 directions. At the edge of this range
  the camera blends towards the sky. The stored triangles still cast shadows and appear in
  reflections. Larger photos use more disk space and memory. The saved file is self-contained.
  [Headless replay](extensions.md) can fit the boundary to a previously saved landscape.

In `config/spectralgi.properties`, `secondaryTerrain` (0, 1 or 2) selects off-screen meshing.
`secondaryBuilds` bounds extra submissions per frame (default 5, range 0 to 12). Lower it if
the first seconds in a new area stutter. The other keys are `distantChunks`, `storedTerrain`,
`aerialPerspective`, `waveSpectrum` and `captureHorizon`. The atmosphere must be on to use
the far terrain layers. Setting `horizonChunks=0` disables both of them.

When the game draws farther than the full-detail trace, the renderer uses observed
surfaces between those two distances. A coarse mesh can stand in while a closer
surface is waiting for upload. This lets more of the shore cast shadows and appear
in reflections. To leave that band to the game's raster renderer, set
`horizonRing=false` and restart. This can help on a tight memory budget.
`horizonQuads` limits the one-block mesh only. Lowering it can increase the
amount of coarse geometry. Newly visited chunks can still take time to appear.

## 4. Photos (offline rendering)

1. Look at what you want to photograph and press **F9**. The scene around you (terrain, entities, lights, the
   camera, time and weather) is saved and a job is added to the render queue.
2. Open the **render queue** (F7 > Render queue, or the button on the title screen) and press **Start rendering**.
   While the queue renders, the game shows vanilla graphics (the GPU belongs to the queue); you can also leave the
   world and let it render from the title screen.
3. The job row shows progress and error estimates. **View image** shows the picture as it converges.
   **Pause** stops the queue after the current pass. Most photos can resume after a completed image pass.
   **SPPM and Metropolis restart from scratch** when you run the job again.
4. Look in `spectralgi/renders/<job>/` in the game folder. `render.txt` lists the settings and output files.
   PNG output gives you `final.png` and, with an active shader pack, `final-post.png`. EXR output includes
   the raw linear `beauty.exr`, helper layers such as `albedo.exr` and `normal.exr`, and `denoised.exr`
   when denoising is enabled.

If present, keep `beauty.sgstars` with the raw EXR. It lets the denoiser
distinguish [catalogue stars](reconstruction.md) from isolated noise when you develop the film again.
A film sequence can have a matching `.sgstars` file per frame.

In visible precipitation, `weather.exr` holds premultiplied linear RGBA. Place it over the clean image
with `weather.rgb + (1 - weather.a) * clean.rgb`. The result is in `composite.exr` and feeds the PNG.
The raw `beauty.exr` stays free of streaks and flakes. Packs that change the illuminant, sky bands
or detector also affect rain and snow. Keep signed channels through linear compositing.

For an editor that expects nonnegative RGB, choose **Nonnegative RGB** with EXR output.
New photos write `color.exr` by default after weather and denoising. It preserves positive
luminance and allows HDR highlights above 1. Movies have an independent **RGB sequence**
option, off by default. Each 4K float RGB layer takes about 95 MiB. To convert an older
SpectralGI file without re-rendering, see [RGB export](reconstruction.md#export-nonnegative-linear-rgb).

Jobs can be re-rendered with other settings, duplicated, reordered, and exported to a single `.sgjob` file that
another computer can import.

For a long photo, save the scene and use [a detail render](testing.md#inspect-a-detail-at-final-resolution)
to inspect the clean image at the target resolution. The [serial runner](testing.md#a-series-of-stills)
can render several captures with a free-space reserve, pause and resume from a checkpoint.
Add `"gallery": "en"` to the plan before starting it. Refresh `<plan-name>-output/index.html`
to see the finished images. Long PNG and full renders also show a camera preview
before denoising and precipitation, updated about every 30 seconds.

## 5. Offline settings

**Lens** controls optical depth of field for photos and cinema. Start with
the distance in blocks along the camera axis. For a lantern two blocks away,
choose focus 2, f/1.4 and a 55 mm sensor. Increase sensor width for a shorter
depth of field without changing framing. The aperture shape and squeeze
control out-of-focus lights. Keep the pupil in a single medium. Pinhole
is the default. Exposure stays constant. An integrator extension must support
the [lens API](ray-queries.md) to use a finite aperture.

F7 > Offline settings edits the defaults of new jobs; a job's own settings can be changed from its row in the queue
until it renders. Every option has a tooltip. The important ones:

- **Integrator extension** appears when a local [integrator](ray-queries.md) is installed. Pick its ID to
  give that extension control of light paths, wavelengths and sampling. The queue uses GPU ray queries,
  retains the progress preview, and applies the usual output settings. Off restores the native choices.
  An imported job needs the matching extension. Cinema opens a session at each sampled time within a frame.
- **Integrator mode.** For water views with a sample or time limit,
  [Water paths](water.md#choosing-a-photo-estimator) can start
  immediately with guided camera paths. Disable this option to compare
  photon gathering on small or difficult caustics.
  **Canopy paths** uses the same survey to start immediately under
  daylit foliage with a sky opening. Switch it off to compare the full
  tile selector under glass, near small light sources or in a dark grove.
  Both switches are independent and apply to budgeted GPU renders.
  For other views, *Adaptive* (default) measures, per 16x16 pixel tile, which estimator is most efficient for
  that part of the picture and uses it there: guided path tracing with photon-owned caustics, or a guided
  bidirectional estimator. Its **Accuracy** is either *all effects (consistent)*, which may merge photons (caustics
  seen through water and glass; the finite radius can blur edges and shrinks as the render goes on), or *unbiased* (path
  tracing and bidirectional connections only; rare caustics converge slowly). With the camera in water, the
  GPU renderer can gather scattered light along the viewing ray in consistent mode only. *Manual* lets you pick one classic
  integrator: path tracing, branched path tracing, BDPT, VCM, progressive photon mapping (PPM / SPPM) or Metropolis.
- **When to stop.** A number of samples per pixel, a time limit, an error threshold, or any combination (the first
  one reached stops the render). The error threshold applies to the chosen **Stop metric** (Noise, relMSE, MAPE or
  RMSE). The renderer checks it after at least 16 passes, once every pixel
  has a measurable error and the image has positive mean luminance. This
  diagnostic can miss rare light paths and finite-radius bias. Set a time
  or sample cap for very dark views. Non-finite moments prevent an error
  stop. If error is the only stopping condition, invalid moments raise an error.
  For the fixed-count unbiasedness result, choose *Unbiased*, select a single device,
  set only a sample count and use the raw EXR. In combined runs the CPU contributes
  as many samples as it finishes while the GPU is rendering. That count can depend
  on the time taken by individual light paths.
  Adaptive counts image iterations, not measuring passes or the individual paths within a tile.
- **Devices.** Built-in integrators can use the GPU, CPU, or both. Combined runs merge independent samples
  by sample count. Java integrator extensions use GPU ray queries.
- **Files** cycles through EXR + PNG, PNG alone and EXR alone. Use PNG for compact proofs.
  Keep EXR when you need the linear film or plan to change exposure later. Light look and the shader
  pack for `final-post.png` appear with PNG output.
- **Photo denoiser** offers OIDN or none. **Film denoiser** also offers OptiX temporal.
  Each queued job keeps its selection when you change the defaults.
- **Scene and media.** *Scene range* (chunks captured around the camera), *Volumes* (scattering in water, haze and
  fog), height fog, water turbidity, *Glass dispersion* and *Water dispersion* (wavelength-dependent refraction).
  *Water dispersion* is off by default. It can add significant noise for a subtle colour fringe under water.
  To try wavelength reconnection, turn **Water mesh** off in **Water & PBR** before pressing F9, aim into water
  from air and enable **Water dispersion** for the photo. GPU Adaptive can then try eligible camera paths.
  A displaced water mesh disables this planar solver. [Measured results](validation.md#water-regions-and-cost)
  vary by view.

For a ground layer at sea level, start with density 0.025, base Y 63,
falloff 6 and anisotropy 0.65. At Y 69 the density will be about 37%
of its sea-level value. The [headless renderer](extensions.md) accepts
`--height-fog "0.025,63,6,0.65" --water-turbidity 0.018` for stills and films.

If an old underwater still looks like it was taken in air, use
`inspect reef.sgscene --camera-medium probe` to compare the recorded material
with a geometry estimate. Check the tint, then use
`bake reef.sgscene submerged.sgscene --camera-medium 0x43d5ee03`
to save a separate copy. The example uses tropical water. Missing surfaces
and nested glass can mislead the probe.

The built-in integrators sample four wavelengths at a time. In `render.txt`, `estimator` describes the raw
estimate. Built-in modes can be unbiased relative to the scene model, consistent with finite-sample bias,
or biased by a radiance clamp or bounce cap. A custom integrator is marked `extension-defined`.

## 6. Films

**Cinema and motion** controls frame rate, shutter angle, time samples,
recording interpolation and film denoising. With the shutter off each
frame uses a single instant. At 24 fps, 180° covers 1/48 s. **Each time
sample gets the full sample and time budget**. For path tracing, 9 times
at 32 samples costs 288 samples per pixel per frame. Turn on interpolation
for moving models. If an edge shows multiple copies, increase the number
of time samples or shorten the shutter. See [exposure over time](camera.md#exposure-over-time).

Automatic Adaptive movies with merging disabled now give each exposure
its own random stream. For a movie started with the old policy, use a new
output name to keep the existing sequence intact. A single photograph
does not carry trained proposals across frames.

To save disk space, try [a frame range](camera.md#storage-and-resume)
with `--output png` before a long render. Use `--output aov` for an
external reconstruction pass. The default keeps linear EXRs and PNGs.
Add `--resume on` to continue a matching indexed take.

To [reframe a single view](camera.md#reframing-one-capture), copy the
numbers following `Camera key` in the output of `Headless inspect` into
`pose.txt`, adjust the pose, then add `--track pose.txt --at 0` to
`photo`. Use `--camera-medium probe` when crossing a water surface.
The [stills queue](testing.md#a-series-of-stills) can process several
views of one capture.

To animate the sky and water, copy a [sunrise](../examples/weather/sunrise.txt)
or [shower](../examples/weather/shower.txt) to `weather.txt` beside
`base.sgscene`. The same track works with fixed and moving cameras. Keep
the weather switches you need enabled during capture. A [live proof and
a single-frame check](camera.md#weather-tracks) can help set the timing
before committing to a full offline render.

To leave precipitation and fog alone, start with
[polar night](../examples/weather/polar-night.txt). After the two clocks
and wind, `channels sun night` takes just the solar angle pair, daylight,
moon, stars and aurora. For a still, `--night 1,0 --stellar-sky on`
selects the star catalogue and turns off the built-in aurora.

To pull focus, set a positive f-number and put `focus.txt` in the recording
directory. Each line holds seconds and axial distance in blocks, e.g.
`0 2` then `1.5 5` on the next line. A still `base.sgscene` with only a
focus track is sufficient. See [camera and cinema](camera.md) for the
headless command, interpolation and raw outputs.

1. **F10** starts recording, F10 again stops. A recording stores the scene and how it changes (blocks, entities,
   time of day) together with your camera path.
2. F7 > Recording & cinema: **Add keyframe at camera** places camera keyframes (fly to a spot, add a key, repeat);
   with keyframes, the film follows a smooth path through them instead of the recorded camera. **Clear keyframes**
   returns to the recorded camera.
3. **Queue cinematic render** adds the film to the render queue. Frames are written to
   `spectralgi/renders/<job>/` with names such as `frame-00000.png`. Pausing keeps the completed
   frames. The interrupted frame restarts at its first time sample.

Recordings live in `spectralgi/recordings/`. SpectralGI writes numbered frames, not a video file: any video
encoder turns them into a film.

## 7. Graphics extensions and shader packs

[Native graphics packs](extensions.md) can control sky radiance, water, material response,
the sensor, sampling and post-processing. Save one as `config/spectralgi/graphics.sgi`.
The active world reloads edits and keeps the last valid version after a compile error.
A trusted [Java integrator](ray-queries.md) can also provide its own path loop.
The following compatibility settings apply to OptiFine and Iris shader packs only.

SpectralGI computes the light itself, so a shader pack's lighting, shadow and reflection programs never run. What
does run is the pack's *post-processing*: bloom, depth of field, tonemapping, colour grading, anti-aliasing, the
part that gives a pack its look.

- Put packs (folders or zip files) into `shaderpacks` in the game folder and choose one with F7 > Shader pack.
- F7 > More shows what runs, for example `runs composite4..final (5 of 7 passes, colortex0, HDR in)`: the passes
  that work on a finished image. Passes that need the pack's own shadow maps or lighting buffers are left out.
- **Shader pack look** (50% to 200%) blends between SpectralGI's own picture and the pack's result, or exaggerates
  the pack's look beyond 100%.
- Offline renders can go through a pack as well (Offline settings > Shader pack): the pack then gets the render's
  depth, camera, sun and time, like a frame of the game. Enable PNG output to keep
  both the regular image and `final-post.png` or `frame-NNNNN-post.png`. The game
  resolves the selected pack and its strength at the start of each job. The queue
  waits for the styled PNG before it reports completion. Check `png_shader_pack`
  in `render.txt` for the resolved name or `none`. The standalone renderer has no
  OpenGL pack host. A movie resume checks the pack as well as its output pixels.
  Choose a new output name after changing the look or moving an older styled
  take to the version that checks which texture each chain presents.
  The pack's `wetness` can stay high after the rain stops. While tracing,
  it follows the same drying state as the materials. `rainStrength` tracks precipitation.

Tested with BSL v10.1.8 and Complementary Reimagined r5.10. Packs differ a lot; if a pack cannot run, its status
line says why and the plain picture is shown.

## 8. Files and configuration

| Path (in the game folder) | Content |
| --- | --- |
| `config/spectralgi.properties` | Real-time settings (written by the F7 screens) |
| `config/spectralgi-offline.properties` | Defaults of new offline jobs |
| `spectralgi/queue/` | The render queue (one `.job` file per job) |
| `spectralgi/scenes/`, `spectralgi/recordings/` | Captured photo scenes and film recordings |
| `spectralgi/renders/<job>/` | Results |
| `shaderpacks/` | Shader packs |
| `.spectralgi/native/` | The renderer's native libraries, unpacked from the jar (safe to delete) |

Any setting can also be given on the Java command line as `-Dspectralgi.<name>=<value>`, which overrides the file.
Settings without a button, for the config file: `budgetMs` (frame-time budget of the automatic modes, default 15),
`animatedTextures` (default true), `shaderPackFull` (default true: run every post-processing pass that can run),
`traceRadiusMax` (largest automatic traced distance in chunks, default 12), `hdri` (command line only: a `.hdr`
environment map that replaces the daytime sky).

The Entities control sets `liveEntities` and `tracedEntities`. With lighting enabled, 0 leaves the
visible models to the game, 1 traces the player in third person, 2 traces nearby entities, and
3 traces ordinary boats. Boats with labels or glowing outlines keep their game renderer in mode 3.
The traced model can omit enchantment glint, translucent layers and glowing eyes. If a required
texture cannot be placed the game keeps drawing that entity.

Choose **F7 > More > Weather and water > Terrain & light** to set **Block models** and **Live model limit**.
`blockModels=true` includes vanilla chests, trapped chests, ender chests,
beds, bells, shulker boxes and decorated pots. With live entity lighting,
mode 0 includes them in reflections and shadows. Modes 1–3 also trace
their visible surfaces. The closest `liveBlockModelLimit` candidates
(default 128) inside `liveEntityRange` (default 32 blocks) are eligible.
A model with missing textures, an unsupported layer or a custom renderer
keeps its game draw. Photos and recordings use `entityRange` (default 48)
without the live count limit. They still require loaded chunks and texture space.
See [the default finishes](materials.md#block-models).

## 9. Troubleshooting

- **"Spectral GI: ..." in the chat and vanilla graphics.** The renderer could not start or failed; the message says
  why. The usual causes are an outdated NVIDIA driver, a GPU without RTX, or another rendering mod. The game log
  (`logs/latest.log`) has the details.
- **DLSS does not start.** The status line in F7 shows the reason; SpectralGI then uses the OptiX denoiser.
- **Low frame rate.** Try *Performance* or *Adaptive*, or lower the bounce count. Reducing traced distance
  (F7 > More) saves work but can make distant branches shimmer. The GPU budget does not cover chunk loading.
- **A dark interior.** Indirect light needs bounces: raise *Bounces*, or use the *Quality* preset.
- **Out of memory on the GPU.** Lower the traced distance and the render distance; close other GPU programs.

## 10. Known limitations

- Windows and NVIDIA RTX only. Sodium support is limited to the two versions in section 1. Iris and OptiFine are unsupported.
- The game draws signs, banners, unsupported block models and ordinary particles over the traced picture.
  These overlays do not appear in offline captures. Very distant terrain uses approximate lighting.
- Dispersion and multiple specular bounces under water can need many samples. In Manual mode,
  **Manifold caustics** adds a direct sun connection through horizontal water with optical waves
  for Path and Branched. The ordinary walk covers extra roots and solver failures. Displaced water
  geometry uses guided paths. Adaptive uses its own caustic strategies.
- OptiFine and Iris pack compatibility covers post-processing. See section 7 for native extensions.
