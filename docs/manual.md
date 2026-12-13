# SpectralGI player manual

SpectralGI v0.2. 中文版: [manual.zh-CN.md](manual.zh-CN.md)

SpectralGI path-traces Minecraft in two ways. While you play, a real-time renderer replaces the game's lighting
frame by frame. For pictures and films, an offline renderer takes as long as you allow and computes the light of a
captured scene to reference quality. The interface follows the game language (English, 简体中文).

## 1. Requirements and installation

- Windows 10 / 11 (64-bit), an NVIDIA RTX graphics card (RTX 20 series or newer, 8 GB recommended) with a current driver.
- Minecraft Java Edition 1.21.1 with Fabric Loader 0.16 or newer and Java 21 or newer. Fabric API is not required.
- For v0.2, put `spectralgi-0.2.0.jar` in the instance's `mods` folder. Move older SpectralGI jars out of
  that folder before starting the game. Do not run Sodium, Iris or OptiFine alongside SpectralGI: they
  replace the same world renderer.

The first start after an installation or an update takes longer: the GPU programs are compiled once (the offline
renderer's about four minutes when the first photo is rendered) and cached by the driver.

## 2. Keys

| Key | Action |
| --- | --- |
| F8 | Path tracing on / off (vanilla rendering is always one key away) |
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
| Reference mode | Accumulates unbiased samples while the camera stands still: a converging preview without denoiser. |
| Neural cache (exp.) | A small neural network learns the indirect light of the scene and ends the paths early. Experimental. |
| Shader pack | Runs the post-processing of an OptiFine / Iris shader pack on the path-traced frame (section 7). |

**More...** holds the options most players never need:

| Option | Meaning |
| --- | --- |
| ReSTIR direct light / ReSTIR GI | Reuse of light samples between neighbouring pixels and frames; much less noise from many lamps and from indirect light. |
| Entities in lighting | Mobs, players and items cast shadows, appear in reflections and, if they glow or hold a torch, light the world. |
| First-person body shadow | Your own body casts a shadow. |
| Light look (bloom / night) | Strong light blooms softly, dim places lose colour towards a cool grey. |
| Far field lighting | Terrain beyond the traced distance is drawn by the game and re-lit to match the traced part. |
| Sun path tilt | Tilts the sun's path towards the south, so noon light is not exactly vertical (0° = vanilla). |
| Traced distance | Chunks around you that are path traced: *auto* follows the render distance up to a cap. |
| Bounces beyond 5 chunks | Path length for distant terrain. |
| Shader pack look | Strength of the shader pack's look (section 7). |
| Daylight aerial perspective (v0.2) | A gentle distance fade with Light look. Default 7%; try 4% for stronger contrast. It switches off with physical haze or under water. |
| Exposure lock (v0.2) | Wait for the brightness to settle, then lock the current multiplier for a pan. Switch it off to resume metering. |

**Forests.** Start with DLSS RR, traced distance *Auto*, haze off and exposure at 0 EV. A short manual trace
can leave treetops to the game's rasterizer. Aerial perspective changes how distant hills separate; haze instead
scatters light. For visible shafts try 0.001 or 0.002. Unlock exposure when moving between open sun and deep shade.

## 4. Photos (offline rendering)

1. Look at what you want to photograph and press **F9**. The scene around you (terrain, entities, lights, the
   camera, time and weather) is saved and a job is added to the render queue.
2. Open the **render queue** (F7 > Render queue, or the button on the title screen) and press **Start rendering**.
   While the queue renders, the game shows vanilla graphics (the GPU belongs to the queue); you can also leave the
   world and let it render from the title screen.
3. The job's row shows progress and error estimates; **View image** shows the picture as it converges. **Pause**
   stops after the current pass; a paused photo continues where it stopped.
4. The results are in `spectralgi/renders/<job>/` in the game folder: `final.png` (the picture), `denoised.exr` and
   `beauty.exr` (linear HDR, with and without denoising), `albedo.exr`, `normal.exr`, `depth.exr` (helper images),
   `final-post.png` (through a shader pack, if one is chosen) and `render.txt` (every setting that was used).

Jobs can be re-rendered with other settings, duplicated, reordered, and exported to a single `.sgjob` file that
another computer can import.

## 5. Offline settings

F7 > Offline settings edits the defaults of new jobs; a job's own settings can be changed from its row in the queue
until it renders. Every option has a tooltip. The important ones:

- **Integrator mode.** *Adaptive* (default) measures, per 16x16 pixel tile, which estimator is most efficient for
  that part of the picture and uses it there: guided path tracing with photon-owned caustics, or a guided
  bidirectional estimator. Its **Accuracy** is either *all effects (consistent)*, which may merge photons (caustics
  seen through water and glass; the finite radius can blur edges and shrinks as the render goes on), or *unbiased* (path
  tracing and bidirectional connections only; rare caustics converge slowly). With the camera in water, the
  GPU renderer can gather scattered light along the viewing ray in consistent mode only. *Manual* lets you pick one classic
  integrator: path tracing, branched path tracing, BDPT, VCM, progressive photon mapping (PPM / SPPM) or Metropolis.
- **When to stop.** A number of samples per pixel, a time limit, an error threshold, or any combination (the first
  one reached stops the render). The error threshold applies to the chosen **Stop metric** (Noise, relMSE, MAPE or
  RMSE), estimated from the render's own statistics; it is a practical stopping rule, not a proof of convergence.
  For the fixed-count unbiasedness result, choose *Unbiased*, set only a sample count and use the raw EXR.
  Adaptive counts image iterations, not measuring passes or the individual paths within a tile.
- **Devices.** GPU, CPU, or both (independent samples of the same estimator, merged by sample count).
- **Output.** Resolution (*display* = the window size at capture), pixel filter, denoiser (*OIDN* for photos,
  *OptiX temporal* for films, or none), PNG with or without the *Light look*, and a shader pack for an additional
  `final-post.png`.
- **Scene and media.** *Scene range* (chunks captured around the camera), *Volumes* (scattering in water, haze and
  fog), height fog, water turbidity, *Glass dispersion* and *Water dispersion* (wavelength-dependent refraction).
  Under water, water dispersion makes renders noticeably noisier for a very subtle effect: switch it off for
  under-water photos.

The picture is computed spectrally (four wavelengths per light path, measured dispersion and absorption), and
`render.txt` states for every render whether its estimator is unbiased or consistent.

## 6. Films

1. **F10** starts recording, F10 again stops. A recording stores the scene and how it changes (blocks, entities,
   time of day) together with your camera path.
2. F7 > Recording & cinema: **Add keyframe at camera** places camera keyframes (fly to a spot, add a key, repeat);
   with keyframes, the film follows a smooth path through them instead of the recorded camera. **Clear keyframes**
   returns to the recorded camera.
3. **Queue cinematic render** adds the film to the render queue. Frames are written to
   `spectralgi/renders/<job>/frame-00000.png ...`; the time budget of the job applies to each frame.

Recordings live in `spectralgi/recordings/`. SpectralGI writes numbered frames, not a video file: any video
encoder turns them into a film.

## 7. Shader packs

SpectralGI computes the light itself, so a shader pack's lighting, shadow and reflection programs never run. What
does run is the pack's *post-processing*: bloom, depth of field, tonemapping, colour grading, anti-aliasing, the
part that gives a pack its look.

- Put packs (folders or zip files) into `shaderpacks` in the game folder and choose one with F7 > Shader pack.
- F7 > More shows what runs, for example `runs composite4..final (5 of 7 passes, colortex0, HDR in)`: the passes
  that work on a finished image. Passes that need the pack's own shadow maps or lighting buffers are left out.
- **Shader pack look** (50% to 200%) blends between SpectralGI's own picture and the pack's result, or exaggerates
  the pack's look beyond 100%.
- Offline renders can go through a pack as well (Offline settings > Shader pack): the pack then gets the render's
  depth, camera, sun and time, like a frame of the game.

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
environment map that replaces the daytime sky), `tracedEntities` (experimental, not in the v0.2 release: 1 path
traces your own character in third person instead of letting the game draw it, 2 every nearby entity; what the
capture leaves out, such as enchantment glint and glowing eyes, is then not shown).

## 9. Troubleshooting

- **"Spectral GI: ..." in the chat and vanilla graphics.** The renderer could not start or failed; the message says
  why. The usual causes are an outdated NVIDIA driver, a GPU without RTX, or another rendering mod. The game log
  (`logs/latest.log`) has the details.
- **DLSS does not start.** The status line in F7 shows the reason; SpectralGI then uses the OptiX denoiser.
- **Low frame rate.** Try *Performance* or *Adaptive*, or lower the bounce count. Reducing traced distance
  (F7 > More) saves work but can make distant branches shimmer. The GPU budget does not cover chunk loading.
- **A dark interior.** Indirect light needs bounces: raise *Bounces*, or use the *Quality* preset.
- **Out of memory on the GPU.** Lower the traced distance and the render distance; close other GPU programs.

## 10. Known limitations of v0.2

- Windows and NVIDIA RTX only; not compatible with Sodium, Iris or OptiFine.
- Real time: block entities with special renderers (chests, signs, banners) and particles are drawn by the game on
  top of the traced picture and do not take part in the lighting; entities do within 32 blocks; very distant
  terrain is lit approximately (far field).
- Offline: under-water views of sunlit open water converge slowly (bright speckles early on); glass with water
  dispersion under water is the slowest case. Manifold caustics (Manual mode, path tracing) can be a few percent
  off in some pools and are off by default in Adaptive.
- Shader packs: post-processing only, as described above.
