# SpectralGI

Path tracing for Minecraft: a real-time OptiX renderer you can play in, and an offline spectral renderer for
photographs and film, in one Fabric mod.

![RTX OFF / RTX ON](docs/images/cherry-grove-rtx.jpg)

> **SpectralGI 0.6.0** · Minecraft Java 1.21.1, Fabric Loader, Windows x64, NVIDIA RTX GPUs.

Version 0.6.0 adds [high-resolution pack streaming](docs/materials.md#large-block-packs),
[adaptive water and canopy photography](docs/water.md#choosing-a-photo-estimator), [nonnegative RGB export](docs/reconstruction.md#export-nonnegative-linear-rgb)
and a [Moon sized for the game](docs/daylight.md#angular-size-and-exposure).
Build [Evening Ginkgo](examples/ginkgo/README.md) to change the shape of a canopy
or [Kiln](examples/kiln/README.md) to author materials and render two scenes from Java.

Films: [*Where the Light Reaches*](https://spectralgi.logicneko.com/#films) (2 min, recorded in the game) ·
[*Measured Light*](https://spectralgi.logicneko.com/?film=show#films) (offline renders) ·
[*How Light Travels*](https://spectralgi.logicneko.com/?film=tech#films) (how it works, 3 min) ·
[In-game comparison](https://spectralgi.logicneko.com/#forest) ·
[Player manual](docs/manual.md) · [What changed in 0.6.0](CHANGELOG.md) · [中文手册](docs/manual.zh-CN.md)

The renderer follows light through windows and waves, models scattering in
ice and snow, and keeps distant terrain in front of clouds. Explore the
[water model](docs/water.md), [materials](docs/materials.md), [extension API](docs/extensions.md)
and [ray queries](docs/ray-queries.md). The [player manual](docs/manual.md) includes installation,
camera controls and known limitations.

| | |
| --- | --- |
| ![Forest lake](docs/images/forest-lake.jpg) | ![Aquarium](docs/images/aquarium-cat.jpg) |
| ![Lantern cellar](docs/images/lantern-cellar.jpg) | ![Coast](docs/images/coast-113400.jpg) |
| ![Reef under water](docs/images/underwater-reef.jpg) | ![Cherry grove](docs/images/cherry-grove.jpg) |

These six images are unretouched offline renders of ordinary Minecraft worlds (1280×720, 30 minutes each on an RTX 5060 Laptop GPU).

| | |
| --- | --- |
| ![Kelp forest](docs/images/kelp-forest.jpg) | ![Lava cavern](docs/images/lava-cavern.jpg) |
| ![Village at dusk](docs/images/village-dusk.jpg) | ![The End portal](docs/images/end-portal.jpg) |

Locations of the short film, captured in the game and rendered with Adaptive: 2560x1440 (shown at 1920x1080), 6 to 9
minutes each on the same GPU, also unretouched.

## What it does

**Real time (while you play)**
- Path-traced sunlight, sky light, emissive blocks and global illumination, with refraction, total internal
  reflection, absorption and dispersion in glass, water and ice. Coarse meshes from the [far terrain cache](docs/manual.md#3-real-time-settings-f7)
  also appear in reflections. The game can draw remaining terrain. For fine branches against sky, keep the traced distance on *Auto*.
- DLSS Ray Reconstruction (DLSS 4.5 model) or the OptiX denoiser; picture presets from Performance to Cinematic and
  an adaptive preset that trades resolution against path depth by what limits the current view.
- ReSTIR direct and indirect light resampling, an optional neural radiance cache, water caustics, sun glitter.
- Entities and held lights take part in shadows, reflections and GI (your own body optionally).
  [Block models](docs/materials.md#block-models) bring chests, beds, shulker boxes, decorated pots and
  bells into the same lighting pass. Use the live model limit to budget crowded storage rooms.
- LabPBR normal and specular maps, generated maps for vanilla textures, [measured optical constants](tools/materials/README.md)
  for eight metals, [brushed finishes, immersion, wet films and local subsurface diffusion](docs/materials.md).
- A scattering atmosphere, moving volumetric clouds with shadows, stars and aurora, branching lightning,
  shutter-integrated rain and snow. A [thin snow layer](docs/daylight.md#surface-snow) settles on exposed ground,
  drifts at ledges and changes reflectance as the grains age. Boats and surface impacts excite waves in nearby connected water.
  Waterfalls and boat wakes can also entrain [bubbles that scatter underwater](docs/water.md#submerged-air).
- **F7 → More... → Weather and water** controls the climate, water tessellation and an optional [continuous
  wavelength preview](docs/live-spectrum.md). The default live path uses RGB for speed. Photos use continuous wavelengths.
  In the preview you can trade noise against time while retaining all four wavelengths.
  [Develop existing films](docs/reconstruction.md#develop-an-existing-film) to try another display, exposure
  or post pack without rerendering the scene.
- [Graphics packs and the Fabric Loader API](docs/extensions.md) can change the sky, light spectra, materials,
  wavelength proposals, detector response and spatial post-processing. A pack travels with its scene
  and runs in the headless renderer. Try [coated iron](examples/packs/temper.sgi),
  [a shoulder for highlights](examples/packs/lamp-rolloff.sgi) or
  [a lens effect](examples/packs/lens.sgi). Extensions can [query loaded blocks](docs/extensions.md#query-loaded-blocks)
  and [choose wavelength-dependent subsurface scattering](docs/extensions.md#set-the-subsurface-profile-of-a-sprite).
- [Photo integrators](docs/ray-queries.md) can replace the path sampling loop from a Java 21 extension.
  The [Prism Path example](examples/prism-path/PrismPath.java) works through Fabric or headlessly.
- Animated textures (lava, fire, kelp, portals) move in the traced picture.
- OptiFine / Iris shader packs can post-process the path-traced frame and offline renders (their composite and
  final passes: bloom, tonemap, grading), with an adjustable strength of the pack's look.

**Offline (photo mode and cinema)**
- F9 queues a photo. Start the render from F7 or the title screen to see a live preview and error estimates.
  Most photos can resume after a pause. SPPM and Metropolis restart from scratch.
- [Check a crop at full resolution](docs/testing.md#inspect-a-detail-at-final-resolution) and run
  [a queue of stills](docs/testing.md#a-series-of-stills) from scene files with pause, resume and a local gallery.
- A [thin lens](docs/camera.md) with a circular or polygonal pupil, optical depth of field and
  keyframed focus pulls. The same lens works for camera paths, light tracing and compatible Java integrators.
- Spectral transport with four hero wavelengths per path: measured dispersion of glass, water and ice, spectral
  absorption of water, participating media (water, haze, height fog and [local mist](examples/spring-mist/SpringMist.java)).
- Integrators: path tracing, branched path tracing, bidirectional path tracing, vertex connection and merging,
  progressive and stochastic photon mapping, Metropolis light transport, on the GPU, on the CPU or on both.
- **Adaptive**, the default integrator: every image tile runs the estimator that measures best for it (guided path
  tracing with photon-owned caustics, or a guided bidirectional estimator), with sample counts and light paths
  allocated by measured variance and cost. At a fixed iteration count, averaging conditionally unbiased estimates
  preserves unbiasedness. The consistent mode can merge photons, with bias at finite radii. On underwater
  path-traced tiles it gathers scattered sunlight along the viewing ray.
- **Wavelength reconnection** can reduce colour noise for eligible camera paths entering water from air.
  GPU Adaptive requires *Water dispersion* (off by default) and a planar interface. Displaced water meshes
  disable this solver. [Equal-time performance](docs/validation.md#water-regions-and-cost) varies by view.
- [Weather tracks](docs/camera.md#weather-tracks) for a change of light, wind or precipitation.
  Use the live renderer for a rehearsal. Then [render the film](docs/camera.md#storage-and-resume) in ranges with a native or [custom integrator](docs/ray-queries.md#render-a-film).
- EXR and PNG output, Open Image Denoise, recorded camera paths with keyframes and a temporal upscaling denoiser.

The two integrator contributions are described, with proofs, in the papers of the companion repository
[PRISM](https://github.com/aidenljk/PRISM).

## Requirements

- Windows 10 / 11 x64 and an NVIDIA RTX GPU (RTX 20 series or newer) with a current driver. Developed and tested on
  an RTX 5060 Laptop GPU (8 GB), driver 621.40.
- Minecraft Java Edition 1.21.1 with Fabric Loader 0.16 or newer, Java 21 or newer. Fabric API is not needed.
- Optional experimental Sodium terrain capture on **0.6.13** and **0.8.15** for Minecraft 1.21.1.
  Other Sodium versions disable tracing. Leave Iris and OptiFine uninstalled. Shader pack post-processing
  is built in.

## Using it

Check the version on the [download page](https://spectralgi.logicneko.com/#download). The v0.6.0 build is
`spectralgi-0.6.0.jar`. Keep only one SpectralGI jar in the `mods` folder of your Fabric 1.21.1 instance.

| Key | |
| --- | --- |
| F8 | toggle path tracing (on by default) |
| F7 | settings: picture preset, denoiser, bounces, effects, shader pack, offline settings, render queue |
| F9 | take a photo (queues an offline render of the current view) |
| F10 | start / stop recording a camera path for a cinema render |

Settings are stored in `config/spectralgi.properties` and `config/spectralgi-offline.properties`; renders go to
`spectralgi/renders/<job>/` in the game directory. The interface follows the game language (English and Simplified
Chinese are included).

## Building from source

Use Python 3.10+, a JDK 21+, 64-bit MinGW-w64 (`g++`) and an NVIDIA GPU driver. The build tools fetch
OptiX 8.1 and CUDA 12.9 headers, NVRTC, Embree, Open Image Denoise and Fabric mappings. The dependency
folder `<deps>` defaults to `.deps` in the checkout. See [`local.properties.example`](local.properties.example).

For a clean build, supply portable MSVC with `<deps>/msvc/setup_x64.bat` and the NVIDIA DLSS SDK 310.9.16
in `<deps>/sdk/dlss-310.9.16` before running `tools/build.py`. The [bridge build](tools/build-ngxbridge.ps1)
uses the SDK headers, `lib/nvsdk_ngx_s.lib` and `lib/nvngx_dlssd.dll`. The [packaging check](tools/build.py)
requires both `ngxbridge.dll` and `nvngx_dlssd.dll`.

```powershell
python tools/instance/prepare_runtime.py     # Minecraft 1.21.1 + Fabric + a Java 21 runtime in an isolated instance
python tools/build.py --deploy               # device code, native DLL, runtime libraries, jar -> build/libs, instance mods
powershell -ExecutionPolicy Bypass -File tools/instance/Launch.ps1 -Menu
```

`--deploy` validates the staged jar before switching versions. Previous versions are moved out of `mods`
to `.spectralgi/rollback/` in the game directory. A rebuild of the same version replaces it in place.

At runtime, if DLSS cannot start, the mod falls back to the OptiX denoiser.

## Tests

[Game-free checks](docs/testing.md) cover the native numerical kernels, Java API, OptiX renderer,
DLSS and optional scene replay. Run `python tools/qa/validate.py all` after building the jar.

```powershell
java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.6.0.jar tools/OpticsCheck.java
```

`OpticsCheck` is the GPU regression suite: energy conservation, Fresnel and Beer-Lambert against closed forms,
dispersion against Snell's law, MIS consistency, floating-origin precision and more; it must end with `PASS`.
`tests/` holds the headless programs that compare the integrators against each other and against references
(`Review3Test`, `SplitTest`, `ReconTest`, `AdaptiveTest`, `CheckpointTest`, ...); run them from a scratch directory
with the jar on the class path.

## Documentation

- [`docs/manual.md`](docs/manual.md): the player manual ([中文](docs/manual.zh-CN.md)).
- [`docs/extensions.md`](docs/extensions.md) covers graphics packs, the extension API and headless tools.
- [`docs/transport-validation.md`](docs/transport-validation.md) records equal-time transport comparisons.
- [`docs/validation.md`](docs/validation.md): forest and flight tests, Adaptive, underwater benchmarks, the reconnection
  rerun and the films' measurements.
- [`tools/film/README.md`](tools/film/README.md): how the three films are shot, rendered and cut.
- [`docs/devlog.md`](docs/devlog.md): the development log with every design decision, measurement and rejected idea.
- [`AGENTS.md`](AGENTS.md): layout, build and verification notes for contributors and coding agents.
- [PRISM](https://github.com/aidenljk/PRISM): the papers on the Adaptive integrator and on wavelength reconnection,
  with their benchmark code.

## License

The source code uses the [Apache License 2.0](LICENSE). See [`NOTICE`](NOTICE) for spectral dataset credits
and terms. Release jars bundle NVIDIA DLSS, Intel Open Image Denoise, Intel Embree and oneTBB under their own licenses
([`THIRD_PARTY_NOTICES.txt`](src/main/resources/THIRD_PARTY_NOTICES.txt)).

SpectralGI is not affiliated with Mojang, Microsoft or NVIDIA. Minecraft is a trademark of Mojang Synergies AB;
NVIDIA, RTX, OptiX and DLSS are trademarks of NVIDIA Corporation.
