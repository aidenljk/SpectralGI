# SpectralGI 0.6.0

[Download](https://spectralgi.logicneko.com/#download) · [Player manual](docs/manual.md) · [中文手册](docs/manual.zh-CN.md)

Install `spectralgi-0.6.0.jar` in the Fabric instance and move any older
SpectralGI jar out of `mods`. Keep 0.6.0 with new captures that use custom
material detail, vertex normals or a larger lunar diameter.

* [High-resolution packs](docs/materials.md#large-block-packs) can keep a compact
  base image and promote nearby material sets within a fixed pool. The renderer
  shares repeated panels, preserves non-cube leaf geometry and uses normals
  authored by the pack. [Animated blocks](docs/testing.md#cost-of-updating-animated-blocks)
  update the colour pages without resending unchanged LabPBR maps.
* [Adaptive photos](docs/water.md#choosing-a-photo-estimator) choose guided camera
  paths for water views and sunlit leaf canopies. The full estimator
  selection remains available.
* [Live water](docs/transport-validation.md) concentrates a fixed number of
  sunlight samples near the camera when close to water at high sun. Glass
  shadows and transmitted photons can skip unrelated surface attributes.
* [The Moon](docs/daylight.md#angular-size-and-exposure) defaults to 3.2°
  in a fresh configuration. Choose 5.72° to match the width of the original
  sprite, or 0.52° for a view from Earth. Total moonlight stays independent
  of disc size. Existing captures and explicit settings keep their angles.
* [RGB export](docs/reconstruction.md#export-nonnegative-linear-rgb) writes a
  nonnegative scene-linear view after denoising and weather. Native film and
  checkpoints retain signed values. The converter accepts existing captures.
* [Extension API 3](docs/extensions.md#author-a-material-once) adds material
  instances and a vertex normal API. [Kiln](examples/kiln/README.md) builds
  two independent Fabric extensions. [Evening Ginkgo](examples/ginkgo/README.md)
  includes a tree generator, supported fan leaves at four texture sizes,
  a [rotatable tree study](examples/ginkgo/README.md#follow-a-leaf-to-its-trunk)
  and examples for cloud placement, lamp power and highlight control.
* [Inspect a pack](tools/materials/README.md#inspect-a-resource-pack-before-loading-a-world)
  to estimate texture storage and check custom leaf models before starting the game.

See [measurements and limitations](docs/validation.md#spectralgi-060),
[interactive examples](https://spectralgi.logicneko.com/wiki/examples/) and
[upgrade instructions](https://spectralgi.logicneko.com/wiki/release/).

# SpectralGI 0.5.0

[Download](https://spectralgi.logicneko.com/#download) · [Player manual](docs/manual.md) · [中文手册](docs/manual.zh-CN.md)

## Upgrading

- Use Minecraft Java 1.21.1, Fabric Loader 0.16 or later, Java 21 or later, 64-bit Windows and an NVIDIA RTX GPU.
  Close the game and move older SpectralGI jars out of the instance’s `mods` directory before installing
  `spectralgi-0.5.0.jar`. Keep your saves, configuration and graphics packs.
- The first launch of a rendering mode can take several minutes while the driver compiles programs.
  A new material pack or a change of transport mode can require another compilation.
- Finish older jobs with the version that created them. Start a new film for Prism Path revision 7.
  Its wavelength sequence differs from revision 6, so the two revisions cannot share a checkpoint.

## In the game

- In a room overlooking a lake, look at the water through a parallel pane. The live RGB camera
  can follow both the reflection and the submerged view. This reduces flicker when the floor
  and the reflected sky differ sharply in brightness. Motion vectors account for the refracted view.
- Small lamps retain a filtered image when they project to less than a pixel. The wood on a stock
  torch reflects light. Its compact, faceted flame uses the colours of the original sprite.
  Set `-Dspectralgi.torchFlame=false` before starting the game to keep the original geometry.
- The day and night views have separate colour adaptation. The default lunar diameter is
  1.25 degrees. The illuminated part of a crescent also changes the shape of its reflection.
  The linear film stays independent of display grading.
- Camera rays stop accumulating cloud light at terrain. Distant terrain uses a compact surface
  cache with a default radius of 64 chunks and a limit of 96. In the single-player Overworld,
  **Read local terrain** can read existing region files. It is off by default and never generates
  new terrain. Multiplayer coverage depends on what the server has sent.
- During a jump, the renderer can keep a coarse hillside visible until a detailed mesh
  arrives. Far surfaces receive the camera's night adaptation and lens glow where the
  game surface wins the depth test. Silhouettes can still change as detail arrives.
- Rough material boundaries and the spatial scattering model now agree on the shading normal
  used for energy transport. Thin translucent sheets and thick materials have distinct masks.
  See [Materials](docs/materials.md) and the [transport experiments](docs/transport-validation.md).

## Photographs and films

- With automatic Adaptive and merging disabled, each GPU exposure now uses a fresh
  sample sequence. Start a new take when upgrading a movie made with those settings.
  A CPU-only movie keeps its previous sequence.
- The camera, bidirectional connections and solar reflections share foreground extinction.
  A thin colour filter ends the first camera segment even when a ray continues to the sky.
- Improved proposals for low sun, two-sided water surfaces, textured lamps and mapped normals.
  Wavelength reconnection depends on the view. The [paired measurements](docs/validation.md)
  include cases where independent sampling is more efficient.
- On eligible offline GPU paths the renderer now traces up to four samples in one launch.
  This reduces launch overhead without adding a film buffer. A failed scratch allocation
  no longer leaves a partially prepared pair for the next queued job.
  See [the scheduling measurements](docs/devlog.md#scheduling-reconnected-paths).
- Use the optional [Tidal Camera](examples/packs/tidal-camera.sgi) for a softer tint in
  shallow water and a partial white balance underwater. It uses the `water_path` guide and
  leaves the scene-linear EXR unchanged.

## Building extensions

- [Ray queries](docs/ray-queries.md) can evaluate a new outgoing direction at a previously
  sampled scattering event. [ScatteringSlice](examples/queries/ScatteringSlice.java) plots
  the directional response without resampling the camera segment.
- Use `WavelengthSampler.sample(SampleSequence, nm, weights)` for the discrete camera sequence.
  Continuous uniform samples still use the double overload. [Prism Path](examples/prism-path/PrismPath.java)
  demonstrates the complete offline sampling loop.
- See the [extension guide](docs/extensions.md) for native graphics packs, Fabric providers,
  custom skies, material programs and film processing.

## Limits

Distant surfaces approximate foliage, roofs, water columns and lighting. An uncaptured region
can still have gaps. Optical dispersion, bright caustics and repeated reflections can need
many samples. The live renderer uses a finite path budget. A reconstructed frame is a preview.
See [testing](docs/testing.md) for reproducible checks and the [manual](docs/manual.md) for
platform, graphics mod and capture compatibility.
