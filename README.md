# SpectralGI

Path tracing for Minecraft: a real-time OptiX renderer you can play in, and an offline spectral renderer for
photographs and film, in one Fabric mod.

![RTX OFF / RTX ON](docs/images/cherry-grove-rtx.jpg)

> **SpectralGI v0.2** · Minecraft Java 1.21.1, Fabric Loader, Windows x64, NVIDIA RTX GPUs.

Films: [*Where the Light Reaches*](https://spectralgi.logicneko.com/#films) (2 min, recorded in the game) ·
[*Measured Light*](https://spectralgi.logicneko.com/?film=show#films) (offline renders) ·
[*How Light Travels*](https://spectralgi.logicneko.com/?film=tech#films) (how it works, 3 min) ·
[In-game comparison](https://spectralgi.logicneko.com/#forest) ·
[Player manual](docs/manual.md)

**New in v0.2:** steadier foliage and distant silhouettes, exposure lock, revised GPU frame pacing and an
underwater caustic estimator. The [measurements](docs/validation.md) include the frame-rate
trade-off, an independent check for light leaking between surfaces, and a case where the beam barely helped.

| | |
| --- | --- |
| ![Forest lake](docs/images/forest-lake.jpg) | ![Aquarium](docs/images/aquarium-cat.jpg) |
| ![Lantern cellar](docs/images/lantern-cellar.jpg) | ![Coast](docs/images/coast-113400.jpg) |
| ![Reef under water](docs/images/underwater-reef.jpg) | ![Cherry grove](docs/images/cherry-grove.jpg) |

All images are unretouched offline renders of ordinary Minecraft worlds (1280x720, 30 minutes on an RTX 5060 Laptop GPU).

| | |
| --- | --- |
| ![Kelp forest](docs/images/kelp-forest.jpg) | ![Lava cavern](docs/images/lava-cavern.jpg) |
| ![Village at dusk](docs/images/village-dusk.jpg) | ![The End portal](docs/images/end-portal.jpg) |

Locations of the short film, captured in the game and rendered with Adaptive: 2560x1440 (shown at 1920x1080), 6 to 9
minutes each on the same GPU, also unretouched.

## What it does

**Real time (while you play)**
- Path-traced sunlight, sky light, emissive blocks and global illumination, with refraction, total internal
  reflection, absorption and dispersion in glass, water and ice. Terrain beyond the traced radius is rasterized
  and optionally re-lit to match. For fine branches against sky, keep the traced distance on *Auto*.
- DLSS Ray Reconstruction (DLSS 4.5 model) or the OptiX denoiser; picture presets from Performance to Cinematic and
  an adaptive preset that trades resolution against path depth by what limits the current view.
- ReSTIR direct and indirect light resampling, an optional neural radiance cache, water caustics, sun glitter.
- Entities and held lights take part in shadows, reflections and GI (your own body optionally).
- LabPBR resource packs (specular and normal maps); generated material maps for packs without them.
- Animated textures (lava, fire, kelp, portals) move in the traced picture.
- OptiFine / Iris shader packs can post-process the path-traced frame and offline renders (their composite and
  final passes: bloom, tonemap, grading), with an adjustable strength of the pack's look.

**Offline (photo mode and cinema)**
- F9 captures the scene around you; the render queue renders it later, also from the title screen, with pause and
  resume, live preview and error estimates.
- Spectral transport with four hero wavelengths per path: measured dispersion of glass, water and ice, spectral
  absorption of water, participating media (water, haze, height fog).
- Integrators: path tracing, branched path tracing, bidirectional path tracing, vertex connection and merging,
  progressive and stochastic photon mapping, Metropolis light transport, on the GPU, on the CPU or on both.
- **Adaptive**, the default integrator: every image tile runs the estimator that measures best for it (guided path
  tracing with photon-owned caustics, or a guided bidirectional estimator), with sample counts and light paths
  allocated by measured variance and cost. At a fixed iteration count, averaging conditionally unbiased estimates
  preserves unbiasedness. The consistent mode can merge photons, with bias at finite radii. On underwater
  path-traced tiles it gathers scattered sunlight along the viewing ray.
- **Wavelength reconnection**: when the camera looks into water from air, eligible paths reconnect the four
  wavelengths to the same first scattering vertex. This addresses colour noise from dispersion, not the
  underwater camera's difficulty sampling a refracted light.
- EXR and PNG output, Open Image Denoise, recorded camera paths with keyframes and a temporal upscaling denoiser.

The two integrator contributions are described, with proofs, in the papers of the companion repository
[PRISM](https://github.com/aidenljk/PRISM).

## Requirements

- Windows 10 / 11 x64 and an NVIDIA RTX GPU (RTX 20 series or newer) with a current driver. Developed and tested on
  an RTX 5060 Laptop GPU (8 GB), driver 621.40.
- Minecraft Java Edition 1.21.1 with Fabric Loader 0.16 or newer, Java 21 or newer. Fabric API is not needed.
- Other mods that replace the world renderer (Sodium, Iris, OptiFine) are not supported.

## Using it

Check the version on the [download page](https://spectralgi.logicneko.com/#download). The v0.2 build is
`spectralgi-0.2.0.jar`. Keep only one SpectralGI jar in the `mods` folder of your Fabric 1.21.1 instance.

| Key | |
| --- | --- |
| F8 | path tracing on / off |
| F7 | settings: picture preset, denoiser, bounces, effects, shader pack, offline settings, render queue |
| F9 | take a photo (queues an offline render of the current view) |
| F10 | start / stop recording a camera path for a cinema render |

Settings are stored in `config/spectralgi.properties` and `config/spectralgi-offline.properties`; renders go to
`spectralgi/renders/<job>/` in the game directory. The interface follows the game language (English and Simplified
Chinese are included).

## Building from source

Requirements: Python 3.10+, a JDK 21+, 64-bit MinGW-w64 (`g++`), an NVIDIA GPU driver. Everything else is downloaded
by the tools into a dependency folder (`.deps` in the checkout unless `local.properties` says otherwise, see
[`local.properties.example`](local.properties.example)): OptiX 8.1 and CUDA 12.9 headers with NVRTC, Embree,
Open Image Denoise, Fabric's mappings.

```powershell
python tools/instance/prepare_runtime.py     # Minecraft 1.21.1 + Fabric + a Java 21 runtime in an isolated instance
python tools/build.py --deploy               # device code, native DLL, runtime libraries, jar -> build/libs, instance mods
powershell -ExecutionPolicy Bypass -File tools/instance/Launch.ps1 -Menu
```

`--deploy` validates the staged jar before switching versions. Previous versions are moved out of `mods`
to `.spectralgi/rollback/` in the game directory. A rebuild of the same version replaces it in place.

The DLSS bridge (`native/ngxbridge.cpp`) is the one part that needs MSVC and the NVIDIA DLSS SDK 310.9.16
(`<deps>/msvc` with a `setup_x64.bat`, `<deps>/sdk/dlss-310.9.16`); without it the mod runs with the OptiX denoiser.

## Tests

```powershell
java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.2.0.jar tools/OpticsCheck.java
```

`OpticsCheck` is the GPU regression suite: energy conservation, Fresnel and Beer-Lambert against closed forms,
dispersion against Snell's law, MIS consistency, floating-origin precision and more; it must end with `PASS`.
`tests/` holds the headless programs that compare the integrators against each other and against references
(`Review3Test`, `SplitTest`, `ReconTest`, `AdaptiveTest`, `CheckpointTest`, ...); run them from a scratch directory
with the jar on the class path.

## Documentation

- [`docs/manual.md`](docs/manual.md): the player manual ([中文](docs/manual.zh-CN.md)).
- [`docs/validation.md`](docs/validation.md): forest and flight tests, Adaptive, underwater benchmarks, the reconnection
  rerun and the films' measurements.
- [`tools/film/README.md`](tools/film/README.md): how the three films are shot, rendered and cut.
- [`docs/devlog.md`](docs/devlog.md): the development log with every design decision, measurement and rejected idea.
- [`AGENTS.md`](AGENTS.md): layout, build and verification notes for contributors and coding agents.
- [PRISM](https://github.com/aidenljk/PRISM): the papers on the Adaptive integrator and on wavelength reconnection,
  with their benchmark code.

## License

Apache License 2.0, see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). Release jars bundle NVIDIA DLSS, Intel Open
Image Denoise, Intel Embree and oneTBB under their own licenses
([`THIRD_PARTY_NOTICES.txt`](src/main/resources/THIRD_PARTY_NOTICES.txt)).

SpectralGI is not affiliated with Mojang, Microsoft or NVIDIA. Minecraft is a trademark of Mojang Synergies AB;
NVIDIA, RTX, OptiX and DLSS are trademarks of NVIDIA Corporation.
