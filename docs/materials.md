# Light transport in block materials

## Starting from a texture

A resource pack can supply LabPBR specular and normal maps. The
[LabPBR channel definitions](https://shaderlabs.org/wiki/LabPBR_Material_Standard)
are the input convention. For vanilla sprites [MaterialMap](../src/main/java/dev/spectralgi/MaterialMap.java)
generates per-texel parameters from the sprite and block family. Veins, patina and relief follow
the texels. The renderer keeps nearest-texel silhouettes. A Fabric Loader provider can also set the
maps in a [material callback](extensions.md#ship-a-fabric-extension).

* Red encodes smoothness. The transport roughness is perceptual and the GGX width is its square.
* Green specifies normal-incidence reflectance in air for dielectrics, an elemental metal ID for
  230 through 237, or colour-derived reflectance for artistic metals. Unassigned high codes in a
  user map keep the artistic behaviour. Internal markers for generated textures are private.
* Blue controls porosity or the strength of subsurface scattering. Porosity changes the soaked
  base colour and water coverage. Smooth up-facing parts can form a separate glossy water layer.
  Rain exposure is estimated from the local height field. Metal and immersed surfaces skip
  the rain layer. Exposed foliage catches water on the top spray.
  Water can fill the pores of an immersed substrate even when the sky is clear.
  See [submerged beds](#submerged-beds).
* Alpha values 1 through 254 contribute emission. Both endpoints are dark. The emitting quads also
  participate in explicit light sampling where the geometry supports it.

## Large block packs

[Inspect an unfamiliar ZIP](../tools/materials/README.md#inspect-a-resource-pack-before-loading-a-world)
to count potential detail pages, animation grids and replacements for leaf
models. A matching client log supplies the actual atlas dimensions.

[Evening Ginkgo](../examples/ginkgo/README.md) is a working 128–1024 px
pack and a test garden. Two leaf textures and a bark tile serve every
ginkgo in the scene. Each leaf cluster has four sticks and eleven
double-sided cards. Every painted stem starts on a joint, even after the
blockstate has rotated the model. The ordinary leaves of naturally
generated trees keep their original models. Fallen and floating fans
sample parts of the same leaf textures.

The renderer separates the shared texture, the placement of a model
and the lighting of each hit. One 1024 × 1024 albedo, specular and normal
set has 12 MiB of RGBA texels. Repeating that block uses the same set.
The [Kiln examples](../examples/kiln/README.md) generate colour textures
and bake optical parameters using [graph instances](extensions.md#author-a-material-once).

For a large collection, the block stitcher uses a 128 × 128 version of
each eligible texture. The selected full maps occupy a separate part of
the same atlas. Terrain uploads redirect the existing UVs once. A ray
can read the atlas without asking the streaming system for a page.
The source pack stays intact. The ordinary Minecraft block atlas sees
the lower resolution version for streaming textures, including when
rendering with the vanilla pipeline.

| Launch option | Behaviour |
| --- | --- |
| `-Dspectralgi.detailPoolMiB=-1` | Automatic. Enter streaming at 32 × 1024² eligible source texels. Allow up to 240 MiB for full-resolution rows. |
| `-Dspectralgi.detailPoolMiB=96` | Stream eligible sprites even in a small pack. Reserve at most 96 MiB for the extra rows. |
| `-Dspectralgi.detailPoolMiB=0` | Keep the original sizes in the stitch. |
| `-Dspectralgi.detailRadius=-1` | Automatic range, in blocks. Set 1–512 for a fixed range or 0 to consider all loaded sections. |
| `-Dspectralgi.keepCompanions=true` | Keep paired `_s` and `_n` files in the albedo stitch as well. Useful for textures referenced only by runtime code. |
| `-Dspectralgi.textureWorkers=2` | Limit concurrent image decodes during reload. The default is one worker per three logical CPUs, capped at four and one per GiB of maximum heap, with at least one. Manual range 1–8. |
| `-Dspectralgi.detailUploadMicros=900` | Target render-thread submission time per frame. Use 1–10000 microseconds for strips of up to 131072 texels, or 0 for an entire sprite. A strip may overrun the target. |
| `-Dspectralgi.detailView=false` | Select detail by distance alone. See [the turning test](testing.md#turning-in-a-room-with-a-full-texture-pool). |
| `-Dspectralgi.detailDepth=false` | Disable near-field correction for cutout masks that disagree with the raster proxy. |
| `-Dspectralgi.detailLog=true` | Report the published sprite, slot and pending count. |
| `-Dspectralgi.detailTimings=true` | Log render-thread CPU time in microseconds, including packing, binding and submitting sections. GPU execution follows submission. This option can produce large logs. |

The budget covers extra RGBA rows for the three planes together.
It excludes the base atlas, entity area, decoder, scene and acceleration
structures. A row must fit its entire width. At 2048 pixels wide a row
of 1024 textures costs 24 MiB. The same square can hold one 1024,
four 512 or sixteen 256 tiles, including mixtures of smaller sizes.
If the budget or atlas height cannot hold a row, eligible sprites stay
at stitch resolution. This applies even to a 1 MiB budget. Use zero to
disable the size reduction. An unscaled atlas can exceed the scene limit
of 268,435,456 texels or 32,768 pixels on either axis. The client checks
both before allocating its upload buffer.

* The loader handles static, square, external block PNGs of 256, 512
  and 1024 pixels. Smaller sprites including 128 stay native. Other shapes
  and animated sprites follow the ordinary loader, including square
  grids and timelines that repeat one frame. Filtering settings and a
  single whole-image frame in `.png.mcmeta` keep the sprite eligible.
  In that case only the 128 px stitch omits the frame declaration,
  so an explicit 1024 px frame still works. See the
  [mixed animation check](testing.md#single-frame-material-declarations-and-animated-grids).
  [Animation tests](testing.md#cost-of-updating-animated-blocks) cover
  1024 × 1024 frames within a 4096 × 4096 sheet. During interactive
  playback the renderer reads the rectangle given by the game's upload
  callback, including its row stride. It copies the new pixels before
  returning. A paused reference view keeps a private copy of only the
  last frame for each animated sprite. Returning to live rendering
  applies these copies before tracing the next view.
  Unreferenced pairs of LabPBR maps are read directly. The loader scans
  model JSON first to preserve suffixes used as actual colours.
* The base filter averages colour in linear light with alpha weights.
  Binary cutouts get coverage control. The PBR loader reuses a small ring
  of buffers and consumes results in atlas order so two simultaneous
  decodes cannot change the winner of an edit. During play, a single
  worker decodes a requested full tile, including normals and optical parameters, into a reusable
  buffer. The render thread publishes it only when the upload succeeds.
  Close surfaces take priority. A slot stays immutable until every
  referencing section moves to its fallback or leaves the scene.
* When eligible textures outnumber the available slots, the live camera
  first filters sections by distance to their bounding boxes. The automatic
  range is twice the distance at which a front-facing block projects to
  128 display pixels. It rounds up to a multiple of eight within 32–512
  blocks, so zooming in can bring more sections into range. A section
  stays active for another 12 blocks on exit to prevent flicker. A range
  of zero removes the distance gate while keeping the memory limit.
* Within this range, a compact bit mask records which four-block cells
  use each sprite. The closest cell sets the priority. A cell well outside
  the view gets a penalty which can at most triple its effective distance.
  This lets a nearby surface behind the camera retain detail in a reflection.
  A small head turn, a step or a change to the field of view need not
  evict anything. The waiting tile must have a clear advantage over
  all occupants of the space it needs. The pool size does not change.
* A still chooses its own set with the same view preference and saves
  the texels and ordinary UVs together. A recording uses distance at the
  first frame and freezes these assignments, so
  a newly visible material may remain at stitch resolution. Texture
  promotions alone never enter the recorded stream of geometry changes.
  Either file opens on another machine without the source pack.
* Specular and normal textures can share identical 16 × 16 pages after a
  full byte comparison. Noisy authored maps can be almost entirely
  unique. Their memory use can approach the dense representation.

### Cutout depth at close range

A coarse mask can leave tiny visible green pixels in the holes in a
full-resolution leaf. At full traced coverage the compositor accepts
the traced depth at blocks marked by resident, promoted cutouts near
the eye. It checks 27 sections, spanning the eye's own 16³ section
and its neighbours. The complete mask occupies 13.5 KiB. A mesh edit,
an outstanding upload or retirement of a slot removes its eligibility.
The ordinary terrain depth test remains in effect outside that mask,
including at the edge of the traced world. The correction requires the
main, matching-size depth attachment and OpenGL 4.5 or
[ARB_texture_barrier](https://registry.khronos.org/OpenGL/extensions/ARB/ARB_texture_barrier.txt).
The mask is at block resolution. It cannot distinguish two independent
mods drawing different surfaces inside the same marked block.

A recorded section uses the fixed movie atlas. The recorder compares
its final terrain bytes, including medium, tint and UV changes. While
the detached base is saving it can compare directly against the source.
The background writer then releases these views and retains a SHA-256
digest per section. Rebuilding an unchanged neighbour adds no terrain
delta. New sections, real edits, removal and reinsertion retain their
order. Entity updates and explicit public `RecordingWriter.create` calls
keep their existing semantics.

### Highlights in the 128 px fallback

A sharp normal map carries information about highlight width. A plain
average can turn a brushed surface into a mirror. The filter uses the
[composite texture principle](https://dev.epicgames.com/documentation/unreal-engine/API/Runtime/Engine/ECompositeTextureMode)
with an adaptation for LabPBR. It recovers the complete unit normal from
the two tangent components and averages the vectors with alpha weights.
The missing squared length `v = 1 - dot(mean, mean)` estimates the spread
inside each footprint. For perceptual roughness `r`, the output is
`(r^4 * (1 - v) + v)^(1/4)`. Constant normals retain their original gloss.

A polished surface can contain an isolated steep scratch. If a direction
occupies a fraction `f > 0.5` of visible area, the filter blends the mean
towards that direction by `2f - 1` before normalization and multiplies
`v` by `(2 - 2f)^2`. A weighted vote finds the candidate, then a second
pass checks the fraction. Ambient occlusion and height remain linear.
This is an approximation to a footprint with many normal directions.
A single isotropic lobe cannot resolve multiple separate reflections.

For metallic surfaces the filter maintains separate counts for named
metals. A mixture of two IDs must never select an unrelated third metal.
Transparent padding has zero weight. The emission reducer treats the
LabPBR sentinel 255 as dark and carries fractional emission into the
next occupied cell. The selected full texture bypasses all these reductions.

### Shape-changing leaves

For cutout leaves the captured quads define the geometry. A leaf block
can use a sprite from a different namespace. The owner block tag can
identify the plain cutout in that case. Explicit panels keep their own
shape, orientation and UVs. Ordinary cubic leaves retain their existing
foliage treatment. Solid fast leaves have no cutout coverage.

A face can be in the next block or outside the section. On the render
thread, the atlas owner indexes the leaf models for the current world,
including every weighted child of a standard model and each matching
multipart component. A corner must agree in position and UV after one
common integer translation. Cyclic permutations and reversed winding
are allowed. The tolerance is 1.5 compact vertex units (1.5 / 32768).
The translated block must still match the source leaf type. This test
classifies a face. It never snaps the mesh to the template.

Untinted boxes using a fully opaque single-frame sprite can form a
woody support. All four corners must meet at least three faces of the
same sprite. The support keeps the solid or cutout layer supplied by
the terrain builder. It receives no leaf transmission. This convention
works across the seven directional lists of one model. A branch drawn
as a flat cutout on a shared translucent leaf sprite is ambiguous. Give
it a separate opaque box for the woody response.

The index holds at most 32,768 non-cubic candidate faces, visits up to
eight nesting levels and asks custom generators for one deterministic
variant. Dynamic or unrecognised meshes still come from the captured
vertex buffers, with a block lookup from the face centre as a fallback.
Add `-Dspectralgi.detailTimings=true` to check the index size, skipped
block types and build time in the client log.

If a model supplies both windings for a renderer with back-face culling,
one two-sided panel can serve both sides. The section builder compares
adjacent panels in opposite cyclic order. It requires exactly matching
positions, UVs, colour bytes and material, one flat tint and an affine
chart on a parallelogram. A warped face, a mirrored UV seam or a different
back texture stays separate. The first face defines the tangent frame.
The reduced count is used by uploads, snapshots, recordings and hit IDs.
Set `-Dspectralgi.keepLeafBacks=true` before loading a world to retain
both face IDs, for example when comparing with a previous capture.

A compact terrain builder may deliver the supports in separate batches
by culling direction. For matched leaf models the section writer gathers
their faces into one run per owning block. Solid supports follow the
baked model order, with capture order breaking ties. Sheets retain their
relative order for the opposite-winding test. Grouping never changes
the corners, UVs or diagonal of a face. A ray query identifies the face
in this captured section, so use snapshot-local IDs when debugging.

The native builder shares a triangle acceleration structure for repeated
panel models only when the translation reconstructs every original
position exactly. Flat tints can vary per copy. Packed face identities
are retained by the ray query API. Sections with little repetition or
unsupported data use the ordinary triangle path. On supported devices,
an opacity micromap can resolve uniform parts of a mask. Mixed regions
still test the actual texture. Translated pieces with identical triangle
UVs at the same subdivision can reuse their classified opacity bits.
For an inferred model without an explicit leaf profile, the first
panel can carry a run-start bit (`0x8000`). The builder proposes a
translation from the mean of all corners in that run. Legacy sections
can use the centre of each face. The exact reconstruction check applies
to both. A run may include a solid support (`0x200`), a cutout support
(`0x204`) or a leaf (`0x704`). Inspect the low 8 bits for the surface
kind. The high pigment byte is independent of the run-start bit.

A CPU cache keeps up to 64 triangle masks. On the GPU, triangles can
index a common pattern and separate models can share a micromap array
when its subdivision level and all packed bytes agree. A patch to the
atlas clears overlapping CPU masks and turns off the affected placements'
micromaps. Those placements retain the triangles and consult the current
alpha value at each hit. Ordinary opaque and uninstanced cutout faces can
change texture coordinates while retaining their acceleration structure.
A change of geometry, material, contact data or a UV-dependent panel
requires a rebuild. Use `SPECTRALGI_PANEL_INSTANCES=0` to compare unshared
terrain and `SPECTRALGI_PANEL_OMM_BAKE=0` to compare without the bake.

The [tree study](../examples/ginkgo/README.md#follow-a-leaf-to-its-trunk)
lets you inspect a baked model and its joints in a browser.
The [capture checker](../examples/ginkgo/verify_capture.py) reads a
snapshot through the public scene loader. It checks each baked cluster
against the rotations and variants allowed by the pack and counts
coincident stem pivots with their multiplicities. This catches an extra
card replacing a missing one at a different joint. It also checks the
leaf role of each fan and the positions of the woody support faces in
both solid and cutout layers.

This path operates on the baked terrain mesh. External geometry added
only by a shader at draw time needs its own mesh provider. To author a
smooth mesh in a scene, see [corner normals](extensions.md#author-a-material-once).

## Optical constants

The [source table, bibliography and bake](../tools/materials/README.md) cover Fe, Au, Al, Cr, Cu,
Pb, Pt and Ag. The spectral path evaluates complex Fresnel at the actual wavelength. The fast
path uses a tabulated RGB response. Both account for the incoming medium. Surface roughness,
tarnish and the colour of the Minecraft sprite are artistic controls. A clean spectral curve
does not specify the finish of a real block.

[Thin films](extensions.md#thin-films-and-detectors) add an interference layer. The spectral
path combines the two interfaces at each polarization before averaging intensities. It carries
unpolarized radiance between bounces. Arbitrary stacks, polarization memory and coherent
propagation through the scene are outside this model.

## Brushed conductors

Try [brushed.sgi](../examples/packs/brushed.sgi) on iron or copper. The expression returns
a world-space direction along a scratch. Project it into the shading plane and clamp the
projected length to obtain strength s. With isotropic width a, the two widths are
a/(1+2s) along the scratch and min(1,a(1+2s)) across it. The sign of the vector has no
effect. A zero projection restores isotropy. The lobe broadens *across* the grain.

The sampler stretches a local view into the isotropic frame and samples visible GGX normals
by [spherical caps](https://arxiv.org/abs/2306.05044). The forward and reverse densities
include the same stretching as the evaluation of D and height-correlated Smith masking.
See [Heitz on GGX VNDF sampling](https://jcgt.org/published/0007/04/01/).

A rough conductor loses energy if interreflection between microfacets is omitted. The renderer
uses a reciprocal separable approximation. At unit Fresnel, write L(v) for the missing directional
reflectance. The extra BRDF is L(v)L(l)/(pi A), with A the cosine-weighted mean of L. Multiplying
by the actual Fresnel return factor accounts approximately for absorption on further encounters.
The [lookup generator](../native/brushed_lut.h) integrates the single-scatter escape probability
over visible normals. It cancels the distribution and the incident masking factor analytically.
It stores L on a grid in square root of view cosine, folded azimuth, square root of wide width and
log aspect ratio. It integrates the interpolated profile for A. The CPU and GPU share
one generated table. A program without anisotropy needs no such volume.

A fixed-light check uses the same iron, copper and gold blocks, a warm lantern,
a blue soul lantern and a white ceiling panel. Clear embedded programs with
`Headless bake captured.sgscene clean.sgscene --pack none` before applying independent
controls. A pack normally overrides only the stages it defines. Use roughness 0.47
and compare vectors `vec3(0,0,0)`, `vec3(0,.92,0)` and `vec3(0,0,.92)` in the
`anisotropy` stage with a fixed seed. The reflected lantern stretches across
the front faces for Y grain and along their height for Z grain. The raw linear
film is the source for energy measurements. The PNG also includes the view
transform, bloom and denoising when enabled.

## Diffuse spectral shape

New captures select [measured references](colour.md#measured-diffuse-references)
on selected natural and built surfaces. The atlas keeps the biome tint, texture,
normal, roughness and colour under equal-energy light. The shape of the spectrum
changes the response to coloured light. A resource pack's specular map takes
priority. For a different assignment, see [pigment selection](extensions.md#surface-finishes-and-pigment-selection).

## Backlit leaves

Look through a canopy at a bright patch of sky, then walk around the same tree
to see the sunlit side. The atlas still sets the reflected colour. Light coming
through each leaf now takes on a different spectrum. The largest visible change
is the loss of blue through a broadleaf. The texture cutouts, stable leaf directions
and gaps in the canopy still decide how much direct sunlight gets through.

The [Hovi and Rautiainen dataset](https://doi.org/10.17632/nvgjcn5nsx.1)
measures hemispherical reflectance and transmittance on the same samples.
We use 216 samples from five species, restricting the conifers to the two
months with consistent needle carriers. The [data record](../src/main/resources/assets/spectralgi/leaves.txt)
lists the species, dates and counts. To allow reciprocal paths through a thin
leaf we average its two sides where available, then take the median across
samples at each wavelength. Spruce has only side A. We keep 400–830 nm
at 1 nm spacing and hold the first pair constant at shorter wavelengths.
Linear interpolation runs on the two quantities independently.

| Ratio of transmitted to reflected light | 440 nm | 550 nm | 670 nm |
| --- | ---: | ---: | ---: |
| Oak | 0.102 | 0.864 | 0.306 |
| Spruce | 0.549 | 0.766 | 0.677 |
| Birch | 0.173 | 0.713 | 0.333 |

Write `D` for the matched diffuse spectrum, `t` for the LabPBR transmission
share and `R,T` for the measurements. The two lobe weights before angular
coupling and interface losses are

```
reflection       = (1-t) D
transmission     = min(t D T/R, 1 - (1-t) D)
```

At the default half share the lobes reproduce the measured ratio up to the
energy limit. Equal probability for the two sides still covers all wavelengths.
The angular distribution and absolute brightness are approximations. In particular
a leaf block represents many leaves. It has no individual leaf thickness or
explicit stem network. RGB preview uses the ratio of equal-energy colour
integrals with negative components clipped. Use live spectrum or a photo
for narrow lights. In RGB reuse a measured leaf can receive a connection,
but a second vertex with unequal lobes stays on the ordinary walk.

This assignment applies to fancy vanilla oak, dark oak, birch and spruce,
unless the resource pack supplies a specular map. Fast leaves stay solid.
Older captures preserve their original transmission. Extensions can also
assign pine and aspen through [LeafOptics](extensions.md#ship-a-fabric-extension).

## Rough pigments under a dielectric surface

In **Water & materials**, turn on **Rough diffuse** and look along a
sand bank or a stone wall. Put the sun behind the camera. The coarse face
returns extra light toward the source. Walk around to face the light and
the diffuse return drops. This effect is directional even if there is
no normal map. The LabPBR red channel controls both the interface width
and pigment roughness. There is no extra texture to paint. Metallic
texels, thin transmission, leaves and spatial diffusion exits keep their
separate laws. Captures made before this option keep the earlier coupling.

The signed angular term and the treatment of higher orders follow
[Portsmouth, Kutz and Hill, EON](https://arxiv.org/abs/2410.18026).
An additional dielectric layer changes the light available to the pigment.
Multiplying the completed lobe by Fresnel transmission at both ends would
lose light. We integrate over the angular distribution actually admitted
by the boundary. Here is the construction used in
[rough_diffuse.cuh](../native/rough_diffuse.cuh).

* Let `v` and `l` be the positive shading cosines. Subtract the directional
  reflectance of single-scatter GGX with exact dielectric Fresnel from one
  to get `T(v)`. Write `t` for its cosine-weighted mean. Each direction
  gets a factor `b(v) = T(v) / sqrt(t)`.
* For the tangent-plane dot product `s` of the two unit vectors, use
  `g = s / max(v,l)` for positive `s` and `g = s` otherwise. Integrate `g`
  over azimuth and over cosines distributed with density `2 l T(l) / t`.
  Call the result `G(v)`. After azimuthal integration, the integrand is
  proportional to `sin(theta_v) sin(theta_l) (1 / max(v,l) - 1)`. For
  each fixed light direction's cosine it decreases as `v` increases.
  Thus `C = G(0)` bounds the response. Two running integrals give the
  whole row in [fresnel_lut.h](../native/fresnel_lut.h).
* Set `U(v) = C - G(v)` and `M` to its mean with the same density.
  For perceptual roughness `r`, define `A = 1 / (1 + r C)`,
  `B = r A`, and `q = B M`. With pigment reflectance `d` at the current
  wavelength, the diffuse BRDF is

```text
b(v) b(l) / pi * [ d A (1 + r g) + d² (1 - q) B U(v) U(l) / ((1 - d q) M) ]
```

For `d = 1` the first term integrates to `T(v) (1 - B U(v))` and the
second returns `T(v) B U(v)`. The model is reciprocal and a lossless
pigment returns all the energy left by the interface. With matched
indices the resulting lobe reduces to EON. This is an energy model for a
rough dielectric over pigment. It approximates internal transport by an
angular average. It does not trace the microscopic surface.

The GPU samples a four-channel volume with 66 × 33 × 113 texels.
Neutral F0 in air shares a lookup pair over the four wavelengths.
An immersed surface uses the incident index at each wavelength. The
diffuse proposal is still cosine-weighted. Reflective and diffuse samples
use the same full evaluation and mixture PDF in either direction.

ReSTIR GI reconnects only a nonnegative part whose outgoing factor is
`coupling(v)`. A lower bound for `b(v) / coupling(v)` follows from the
smaller endpoint transmission and the larger endpoint coupling of each
table interval. The single-scatter angular factor has lower bound
`1 - r sin(theta_l)`. Together they give a separable term with the
original reservoir layout. The path walk adds the rest, including
multiple scattering. The full value and sampling PDF are unchanged.

[The host test](../tests/native/rough_diffuse.cpp) integrates the
specular lobe over visible normals and the diffuse lobe independently
over the hemisphere. In 294 ideal white furnaces the largest absolute
error was 0.003202, down from 0.948713. The unit pigment tests deliberately
lift the 0.90 artistic ceiling. With that ceiling the largest measured
total was 0.990951. At F0 = 0.04, GGX alpha = 0.85 and viewing cosine
0.08, white returned 0.241835 before and 0.999497 after. These numbers
concern the bare, flat interface. Normal maps, wet coatings and
volumetric absorption have their own effects. In 250,000 direction
pairs the maximum relative diffuse reciprocity error was below
1.7 × 10⁻⁷. Reconnecting the base changed the divided value by
less than 8 × 10⁻⁸.

[RoughDiffuseTest](../tests/RoughDiffuseTest.java) also checks 3,920
monochromatic GPU evaluations with matched indices. Maximum absolute error
was 1.96 × 10⁻⁵. In a grazing-angle lighting test the predicted central
retroreflection to forward ratio was 10.656. Measured finite-image ratios
ranged from 10.630 to 10.714 across live RGB and spectral transport,
CPU path tracing and all eight GPU photo modes.

## Submerged beds

With `wetSurfaces` enabled, ordinary opaque and cutout surfaces carry
the LabPBR pore fraction to BSDF construction. Only the water side
of the boundary uses the saturated albedo. Air, glass, ice, metals,
foliage, the subsurface channel and zero porosity keep the original
response. The camera and light walks share this rule. There is no
extra air-to-water reflection on a submerged surface.

Filling pores reduces the refractive contrast between a grain and
its surroundings. See [Twomey et al.](https://pubmed.ncbi.nlm.nih.gov/18231193/)
and [wet beach sand measurements](https://pmc.ncbi.nlm.nih.gov/articles/PMC4226492/).
Here the blue byte divided by 64 represents the fraction $p$ of
transport scattering exposed to the liquid. This is an artist control.
For a smooth dielectric grain of index 1.50, integrating the angular
loss over projected area and successive internal reflections gives
transport efficiencies of 0.34991 in air and 0.07298 in water.
The [independent quadrature](../tests/native/pore_transport.cpp)
computes their ratio $r$ and checks the half-space response.

We keep absorption fixed. For each diffuse channel $R$ before spectral
reconstruction, scale the reduced scattering by $s=1-p(1-r)$ and solve

$$
\frac{(1-R_\mathrm{wet})^2}{2R_\mathrm{wet}}
 = \frac{(1-R)^2}{2Rs}.
$$

The [implementation](../native/immersion.cuh) uses a rationalized
root, including black. This half-space model approximates a saturated
granular substrate. It does not infer grain size, mineral composition
or saturation time from a texture. [ImmersionTest](../tests/ImmersionTest.java)
isolates this change under a nearby light in both spectral and RGB walks.

## Wood grain

Look down a sunlit wooden floor, then turn across the boards. The
bright band follows the sprite's grain. Planks use the U axis, stripped
log and stem sides use V. End grain and bark keep their original surface.
The default fractions are 0.20 and 0.26, rounded to a byte. These are
artistic choices for Minecraft. A supplied specular map wins. Existing
scenes need a new capture or a [grain hook](extensions.md#surface-finishes-and-pigment-selection).

[Marschner et al., Measuring and Modeling the Appearance of Finished Wood](https://www.cs.cornell.edu/~srm/publications/SG05-wood.html)
describe directional scattering from subsurface fibres. Our model uses
a reciprocal cone on the cosine disk. It represents local directional
return from the substrate. There are no measured species fits, growth
rings or spatial diffusion in this lobe.

### Model and sampler

Let `u` be the unit fibre tangent projected onto the shading plane,
`x = dot(u, wo)`, `y = dot(u, wi)` and `r(t) = sqrt(1 - t²)`.
Both directions point away from the surface. For a width
`w = .08 + .17 sqrt(alpha)`, define the triangular density
`D(t) = max(0, 1 - abs(t)/w)/w`.

1. Draw `y` from the triangular distribution centred on `-x`. Reflect
   tails at ±1. The density `p(x,y) = D(x+y) + D(2 - abs(x-y))` is
   symmetric and integrates to one even at grazing angles.
2. Draw uniformly along the projected chord of length `2 r(y)`.
   The density per steradian is `cos(theta_i) p(x,y) / (2 r(y))`.
   Use the usual lobe selector for the mixture with cosine and GGX.
3. The reciprocal kernel is `K = p(x,y) / (2 max(r(x),r(y)))`.
   Its cosine-weighted integral cannot exceed one because the
   denominator is at least as large as the sampled chord. Numerical
   evaluation bounds the half-chord below by one millionth.
4. Replace the chosen fraction of rough diffuse return with
   `rho T(wo) T(wi) K`. Here `rho` is the pigment reflectance and
   `T` is the directional transmission of the existing GGX boundary.
   Restore the mean transmission removed by LUT normalization. The
   fibre return then spends at most the admitted energy `T(wo)`.
   The water coat and GGX specular terms remain separate.

[The implementation](../native/wood.cuh) packs the unsigned fraction
and two octahedral coordinates into a 24-bit integer. A direction can
reverse sign without changing its response. No LabPBR texture channels
or extra dimensions in the random sequence are needed. The GI reservoir
skips these contacts. The ordinary walk still samples them. The RGB
ambient floor retains the isotropic approximation.

[Native checks](../tests/native/wood.cpp) compare hemisphere integration,
forward and reverse scattering, inverse sampling and rotated UVs.
[Wavefront checks](../tests/SheenTest.java) use the public ray interface.

## Wool, carpet and pile

Generated wool and woven carpets carry a fibre coverage of 224/255 in
the quad. Moss carpet is excluded. A resource pack that provides the
specular atlas for that sprite controls its material. All LabPBR channels,
including porosity, remain available. `sheen=0` disables the pile for
comparison. The [extension](extensions.md#stages-and-units) can assign
a different coverage on ordinary opaque surfaces or cutouts.

### Scattering law

The normal distribution is an [SGGX ellipsoid](https://research.nvidia.com/sites/default/files/pubs/2015-08_The-SGGX-microflake/sggx.pdf)
with shape `diag(1,1,a²)` in the shading frame. The shorter normal axis
concentrates the microflake normals around the tangent plane. We use the
single scattering solution for a finite slab as in
[SpongeCake](https://sites.cs.ucsb.edu/~lingqi/publications/paper_spongecake.pdf).
For view and light cosines `v`, `l`, half-vector cosine `h`, and normalised
slab thickness 0.42, the unit-albedo BRDF is

```text
a = 0.13 + 0.24 roughness
S(v) = sqrt(1 - (1-a²) v²)
D(h) = a³ / (pi (a² + (1-a²) h²)²)
K = l S(v) + v S(l)
B(v,l,h) = D(h) (1 - exp(-0.42 K / (v l))) / (4 K)
```

[The sampler](../native/sheen.cuh) stretches the local view by `diag(1,1,a)`,
samples a cosine distribution around this vector and stretches the resulting
normal by the same matrix. Reflection uses `D(h)/(4 S(v))` per steradian.
Directions below the surface have zero contribution. PDF evaluation includes
the ordinary diffuse, GGX and optional water-film proposals as well. A bare
pile can still return diffuse light.

For each wavelength let `d` be the dye reflectance, `t = sqrt(F0) +
(1-sqrt(F0)) sqrt(d)` the effective fibre tint, `E(v)` the directional
integral of `B`, and `M` its cosine-weighted mean. We approximate the
unresolved fibre volume by an angular filter over a diffuse backing.
Repeated returns to this backing have a geometric sum. The covered patch
uses

```text
T(v) = 1 - t E(v)
f = t B + d T(v) T(l) / (pi (1 - d t M))
```

This expression is reciprocal. Its hemispherical return is
`t E(v) + d T(v) (1 - t M)/(1 - d t M)`, bounded by one and equal to one
for a white backing. Mixture by area preserves the bound when the exposed
material also conserves energy. A water film covers both components, with
soaked fibres compacting as their pores fill. A fully immersed patch uses
the submerged substrate. The live GI reservoir excludes pile contacts from
its separable reconnection. The path walk evaluates those contacts.

The tint, thickness, coverage and response to moisture are artist parameters.
This model resolves an angular response, without individual yarn geometry,
an anisotropic weave pattern or measured textile transmittance. The square
root approximates a shorter dyed path in the surface fibres.

### Checks

* [sheen.py](../tools/materials/sheen.py) integrates over azimuth
  analytically and fits only the smooth directional integral. The fit
  uses no runtime texture or extra storage per path. Run with `--check`.
* [sheen.cpp](../tests/native/sheen.cpp) integrates the full directional
  BSDF in two dimensions. For 48 white furnaces the maximum absolute
  difference from unit energy was 0.000100. For 30 mixtures the maximum
  sample versus quadrature error was 0.00559 and the maximum difference in
  accepted probability was 0.00463. The wet film tests use a pigmented
  backing.
* [SheenTest](../tests/SheenTest.java) uses `RayBatch` to compare sampled,
  evaluated and reverse PDFs. It tests white and coloured spectra, authored
  program values, pigment combinations, metal and translucency guards.
* [RoughDiffuseTest](../tests/RoughDiffuseTest.java) isolates the single
  scattering term with black backing. Switching the relative azimuth by
  180° at equal cosine 0.45 changes only `D` for the central ray. Predicted
  backward/forward ratio 10.2941. With a finite disc at 96 spp we measured
  10.4891 in live RGB, 10.3556 in live spectral, 10.2944 in CPU PT,
  10.2938 in GPU PT and 10.2962 in GPU BDPT.

## Subsurface diffusion

The spatial lobe applies to connected rectangular surface patches. Examples include snow,
packed and blue ice, honeycomb and calcite. The author-defined profile is available to
eligible opaque LabPBR blocks. The shader chooses a displacement on a locally unfolded
surface and transports the angular frame across shared edges. A free edge reflects the
displacement. An air gap therefore separates neighbours even when they touch in the image.

[diffusion.cuh](../native/diffusion.cuh) defines the profile, radial density and inverse sampler.
The Christensen–Burley profile is truncated at one block, with the two exponential masses
renormalized. The three scale values are distances in blocks at 610, 550 and 460 nm.
The proposal mixes these three radial densities and each wavelength uses its own target.
These artist-selected diffusion lengths describe a local surface approximation. Transmission
through a glass pane or a water volume uses explicit boundary transport.

### Retaining the dielectric reflection

With **Rough diffuse** enabled, the dielectric interface reflects at
the incident point x, even on an entirely scattering block. A quartz
highlight therefore stays sharp when a nearby shadow edge turns blue.
Earlier captures without this switch retain the original mixture.

Let q be the local profile strength times its mask, both in [0, 1].
The proposal in [spatial_boundary.cuh](../native/spatial_boundary.cuh)
chooses the local branch with probability 1 − 0.75 q. This branch
scores the full specular term plus (1 − q) of the rough pigment
response. The other branch scores the spatial kernel. The proposal
leaves support for reflection when q = 1. The pass carries its
selection weight, so the factor 0.75 changes variance only. Use the
smaller mask at the two endpoints. On a rejected crossing retain the
diffused light at x, with its wavelength correction.

Each wavelength uses the directional transmission T and cosine-weighted
mean t of the [GGX substrate](#rough-pigments-under-a-dielectric-surface).
The density for a pair of directions v and l includes this angular factor

```text
A_x(v) A_y(l) / (π max(t_x, t_y))
```

Without a normal map, A is T in the geometric frame. A uniform interface
then returns T_x(v) after integration over projected solid angle. A
different finish at y can reduce the return by t_y / max(t_x, t_y).
Both ends assume the same surrounding medium.

A normal map can send the local reflection into total internal reflection
while the geometric chart still admits most of the incident light. At
each end use the smaller of the geometric transmission and the budget
left by the mapped reflection. A back-facing map falls back to the
geometric normal for that direction. Keep the original means t and use
the geometric cosine for the spatial proposal and its density.

There is one important grazing case. A mapped mirror direction below the
geometric horizon cannot return its full highlight. For a geometric
cosine g, a mapped cosine s and a dot product c between the normals,
the mirror is below the surface when d = g/2 − sc is positive. Reflection
above the horizon then requires a microfacet slope greater than d.
Using the [GGX visible normal distribution](https://jcgt.org/published/0007/04/01/paper.pdf),
the bound on the reflected fraction is

```text
U = min(1, a²/(a²+d²) + 2a²/(π d max(s, (s+a)/2)))
A = min(T(g), max(T(s), 1−U))
```

Here a is GGX alpha. Use U = 1 when d ≤ 0. For a wet surface use an
upper bound on both GGX widths. The larger water coverage at the two
ends sets the film response. Apply the same directional limit to its
budget at each crossing. This leaves the local reflection unchanged.

The walk carries the entry factors in its throughput. Every light
connection evaluates the other end in the new direction, including
on the adjoint walk. The diffuse exit retains its geometric angular
frame and the roughness of its interface. The GI reservoir leaves
both chart branches to the walk.

The native rough-diffuse check integrates 600 flat white cases and
four mapped cases, then compares 150,000 reciprocal direction pairs.
The probe follows a chart across two different finishes with and without
a mask, in air and in dispersive water. `RoughDiffuseTest` uses black
pigment to isolate the reflection in ray queries and full images.
`BoundaryBudgetTest` follows sampled spectral queries across a two-quad
chart. It checks the integrated local and displaced response, the
angle reported to plug-ins, and rejection at a masked seam.

### Custom diffusion profiles

[DiffusionProfile](../src/main/java/dev/spectralgi/api/DiffusionProfile.java)
packs three scale knots and the spatial weight into an existing kind-9
quad. The scale codes are 7–63 in bits 10–15, 16–21 and 22–27.
The scale is `2^((code-7)/8)/512` blocks. Bit 8 selects the LabPBR mask.
Bit 9 is the high bit of the weight. Bits 28–31 hold the other four
bits, for a total of 32 values from zero to one. These codes leave
built-in profiles 1–6 and all map keys ending in 7 unambiguous. The
renderers reject incomplete triples when building the graph.

The maximum rounding error is 4.43% in a scale and 1/62 in weight.
These are parameters for normalized diffusion, not measured mean free
paths. A change in any encoded parameter separates neighbouring patches.
Identical words allow compatible faces to join, even if the underlying
sprites differ. To mix materials within a sprite, supply a mask. The
transfer probability uses the smaller mask at the two endpoints. This
keeps the spatial kernel symmetric. A masked-out exit returns its
sample to the incident surface with the radial importance correction.

`MaterialMapTest` checks 32,769 round trips including words that would
otherwise look like pigments. The native diffusion test checks both
ends of the scale interval, chart seams and normalization. See
[the atlas callback](extensions.md#set-the-subsurface-profile-of-a-sprite)
for a complete example.

## Finite ice and snow

For a closed ice or snow layer, the spatial lobe can transmit light
to the opposite side. The [chart builder](../native/diffusion_graph.h)
checks connected components across section boundaries. Every edge must
have one compatible neighbour. The side walls must span the full
thickness, from 1/16 to one block. Each perimeter tile must match its
counterpart on the back. Mirrored adjacency must then cover both
interiors exactly. This permits a through hole with intact side walls.
An unmatched tile, material boundary or ambiguous edge disables the
pairing. A snow layer resting on a solid block will usually lack a
visible bottom quad. It gets no through path.

After drawing a displacement the walk can reach a different tile of
the incident plane. Reflect the exit, including its outgoing frame,
to that tile's partner. Reflection preserves projected area and commutes
with the displacement on this verified chart. A side exit keeps its
ordinary surface event. The [ray-query test](../tests/SlabTest.java)
uses a single sheet, a 4 by 4 mosaic and an opening in the shell.

The [two-flux model](https://pmc.ncbi.nlm.nih.gov/articles/PMC5293523/)
uses a scattering coefficient S, an absorption term K and the irradiance
attenuation γ = √(K(K + 2S)). For a black-backed slab of thickness d,
the ratio T/(R+T) is γ / (γ + S sinh(γd)). We use this conditional fraction
of escaping flux because the texture and any pigment already set the
remittance. This is a redistribution within the textured lobe. It adds
no energy. The surface scales still control lateral displacement.

* For packed and blue ice we use the near-surface and deeper layers of
  [Cooper et al. (2021)](https://doi.org/10.5194/tc-15-1931-2021).
  A pair of diffuse streams has mean path length twice the vertical
  distance. We set K to twice the reported absorption coefficient and
  fit S to the measured γ at each wavelength. See [the data and model
  extensions](../tools/materials/README.md#glacier-ice). Assigning these
  two Greenland profiles to the Minecraft materials is an approximation.
* For both snow profiles, [Perovich, figure 4](https://www.cambridge.org/core/journals/journal-of-glaciology/article/light-reflection-and-transmission-by-a-temperate-snow-cover/846E2D56FD160E17ACC746867DD4A2F8)
  gives a minimum γ of 5 m⁻¹ at 470 nm, 35 m⁻¹ at 875 nm and S of
  144 m⁻¹. We interpolate γ with a quadratic centred on the minimum.
  The raw two-flux solution at 470 nm gives R = 0.955 and T = 0.0301
  through 19 cm, consistent with that snowpack. The spectral curve and
  use for powder snow are estimates.

[Slab sampling](../native/slab.cuh) splits walks that return to the original
face. One branch reflects the endpoint in the midplane of the box. This
isometry commutes with the surface walk, including its inverse. A single
choice serves all wavelengths with a separate weight per lane. Walks ending
on the side walls remain unchanged. Near edges the transmitted percentage
can therefore differ from an infinite slab. The public [ray test](../tests/SlabTest.java)
checks the central region under unit diffuse albedo from both sides.

The two sides have different lateral distributions. Let $U$ be the
normalized CDF of the truncated displacement at the current wavelength
and $t$ the integrated conditional fraction transmitted. Denote the
broader exit by $B$, of mass $m$. Use $m=t$ for a broader transmitted
profile and $m=1-t$ for a broader reflected profile.

$$
P(B\mid U) = m\,p\,U^{p-1},\qquad 1\le p\le 1/m .
$$

The other side takes the complement. Since $U$ is uniform in the
marginal profile, integrating over displacement gives exactly $t$.
The sum at each radius is also unchanged. Thick layers favour larger
displacements on the far face. In a thin, forward-scattering ice slab,
the paths returning to the incident side tend to spread out more.
The approximation changes sides continuously at $p=1$. More precisely,
we model the signed rank contrast $C=2P(r_T>r_R)-1$ from independently
drawn exit radii. With $a=|C|(1-m)$, the exponent $(1+a)/(1-a)$
matches the conditional mean rank $p/(p+1)$ until the probability bound
$1/m$ is reached. The fit is for diffuse escape from bubble-bearing
ice. A ballistic unscattered component is outside this lobe.

For closed blue and packed ice, a [volume walk](../tools/materials/README.md#radius-distribution-of-finite-ice)
sets the marginal lateral distribution. With $X=(1-e^{-r/h})/(1-e^{-1/h})$
the radial CDF is $U=wX+(1-w)X^2$. Linear interpolation in geometric
thickness and wavelength gives $h,w$. The inverse uses
$X=2U/(w+\sqrt{w^2+4(1-w)U})$, including $w=1$. A 540 nm proposal
has positive density on the full disk. Each RGB band and spectral lane
evaluates the density and exit rank at its own wavelength. The normalization
is in $dr$, as in the ordinary diffusion walk.

The thinnest verified dimension selects the profile on **every** face
of the component. This includes adjacent side walls with no opposite
face. A tangent walk that turns a corner has the same radial density
in both directions. Unpaired geometry, snow and user-defined media
keep their original radius distribution. The fit for the radius assumes an
air boundary and normal incidence. The azimuthal correction below also
uses oblique illumination. Water contacts and lateral edges still use a
local slab approximation.

The shared sampling probability uses a 490 nm
reference, retaining a quarter of the marginal probability before
tempering. Each lane evaluates its own conditional response and
divides by the actual rounded branch probability. A [separate photon
walk](../tools/materials/README.md#lateral-spread-in-a-slab) checks
the relative ordering of the two radii.

### Directional spread in ice

On a narrow beam, scattered light tends to travel farther along the
incident direction. It also tends to leave the material in the direction
of the displacement. [Directional dipole theory](https://www.imm.dtu.dk/~jerf/papers/dirsss.pdf)
discusses the first effect. We fit a reciprocal model of both correlations
to [independent random walks](../tools/materials/README.md#oblique-light-in-ice).
It applies only to the coupled subsurface lobe of verified ice shells.

Parallel transport the displacement tangent and the incident direction
across the same edges. Call the along-displacement components of the
incoming and outgoing propagation directions $x,y$ and the other tangent
components $u,v$. Multiply the diffuse response by

$$ (1+a x)(1+a y)-\tfrac12 a^2 u v. $$

The [coefficient](../native/ice_direction.cuh) depends on physical
thickness, displacement and a shared random choice. Reversing the
path negates the displacement and both directions, so the response is
reciprocal. Since $(1+a x)^2\ge(1-a^2)u^2$, the bound $a\le0.81$ leaves
room for quantization while preserving non-negativity. Integrating the
exit hemisphere removes the terms odd in the outgoing tangent components.
Integrating over displacement azimuth then removes $a x$. A walk blocked
by the artist's mask contributes at the origin, with the outgoing
components reversed for reciprocity. The cosine sampling PDF stays the
same. The tangent occupies the unused coating slot of a diffuse exit.

Thick ice shows weaker directional memory in transmitted light. For
each radius and wavelength, let $t$ denote the far-side probability.
Choose the broad component with probability 1/4 and the forward component
otherwise. Their respective far-side probabilities are $4t/(1+3t)$ and
$4t^2/(1+3t)$. Their mixture equals $t$ exactly. The same conditional
rule applies to the sampling and evaluation distributions separately.
This preserves the original radial marginal and the integrated split of
scattered energy, including at intermediate wavelengths. Ballistic light
and the full angular dependence of higher moments remain outside the model.

## Powder on a substrate

[Surface snow](daylight.md#surface-snow) is a thin, finite layer on a
diffuse backing. Its mass $m$ is in kg/m², numerically equal to mm of snow
water equivalent. An 80 µm optical radius does not imply that the coating
is 80 µm thick. For optical radius $r$ in metres and ice density
$\rho=917$ kg/m³, the specific surface area is $A=3/(\rho r)$.

[Ice data](../tools/materials/README.md#pure-ice-in-surface-snow)
give $\gamma=4\pi k/\lambda$ in inverse metres. Use $g=0.85$ and
$B=1.6$ as in [the snow irradiance study, section 3.4.1](https://tc.copernicus.org/articles/13/2169/2019/).
The conversion into dimensionless two-flux coefficients is our closure,
$S=0.75(1-g)mA/2$ and $K=2Bm\gamma/\rho$. With backing reflectance $b$,
$x=\sqrt{K(K+2S)}$ and $h=x\coth x$, eliminate the two internal fluxes to get

$$
R=\frac{b(h-K)+S(1-b)}{h+K+S(1-b)}.
$$

This sums the returns from the backing. At zero absorption $h=1$. The
RGB guide uses this limit. In spectral walks the shader inverts that proxy,
reconstructs the pigment spectrum of the backing and applies the
[slab once per wavelength](../native/snow_optics.cuh). The surface
reflection approaches the 550 nm ice Fresnel value. Normal relief, coat
and roughness use a separate two-crossing ballistic weight. Very thin
patches with visible wood fibres or pile retain that angular lobe and
use the RGB approximation until coverage reaches 99.5%. A snow block
with resolved thickness continues to use its own spatial diffusion chart.

### Powder caught by a canopy

Use the same reflection equation with $b$ equal to the reflected flux
of the leaf. For bare transmitted flux $t$ the coated value is

$$
T = \frac{t\, x/\sinh(x)}{h+K+S(1-b)}.
$$

The numerator uses the single crossing to the far side, with limit
$t$ at zero absorption. The denominator accounts for every return between
the grains and the leaf. We evaluate the paired transmission profile
and enforce $b+t\le 1$ before adding the slab. The coated response is
the same on either side of the effective thin sheet. This models a
spray of leaves in one textured face. It cannot resolve the different
appearance of the underside of an individual leaf.

Let $p$ be the bare translucent share. The nonabsorbing RGB proxy uses
the sum of both fluxes with an uncoloured transmission ratio. We store
$p$ and $\sqrt S$ together in the existing surface word. The proposal
$q=p/(1+S)$ reduces the number of rays sent through thick powder while
preserving support on both sides. In the BSDF the two angular factors
include $1-q$ and $q$. Dividing the fluxes by those same factors makes
the throughput independent of this sampling choice.

## Glass and ice

The LabPBR red channel R of the specular sprite stores smoothness. On clear or dyed glass, panes,
ice and frosted ice the dimensionless width parameter of the GGX slope distribution is
`alpha = (1 - R/255)^2`. R=255 uses the original smooth dielectric solver. The generated vanilla
smoothness values are 255 for glass, 226 for ice and 142 for frosted ice. These are artistic
defaults. Both older captures without the material flag and missing textures default to smooth.
Use [frost](extensions.md) to override the perceptual roughness before squaring. A positive alpha
is bounded below by 1e-5. Dye absorption follows distance inside the volume. Frame coverage on
tinted glass and the frosted boundary on the uncovered area are independent.

The implementation in [rough_boundary.cuh](../native/rough_boundary.cuh) follows the height process
of [Heitz et al.](https://jo.dreggn.org/home/2016_microfacets.pdf) with [spherical-cap sampling of
visible normals](https://arxiv.org/abs/2306.05044). It samples the residual distance to the next
microfacet in negative log cumulative height. Crossing the interface replaces the height quantile
H by 1-H and reverses the local frame. Each interaction uses the two current indices and the exact
dielectric Fresnel probabilities. Clipping a direction after a single interaction would lose light
at grazing angles. The internal walk can also transmit and exit back on the original side.
The camera throughput gets the squared ratio of incident and exit indices once. Flux does not.
Equal indices transmit without scattering and still update the medium. A polynomial survival
tail avoids an order limit. The start of roulette depends on index contrast to avoid large
compensation weights at grazing, almost matched surfaces.

Independent light connections through the resulting non-delta interface would require its angular
density. The path strategies sample this boundary instead. The reverse/forward density ratio
of the internal walk follows from reciprocity and projected solid angle. Both MIS recurrences
include this conversion. Directly visible light and caustics behind the surface can therefore
have higher variance, particularly for small bright sources. The live spectral camera uses
one representative wavelength with PDF compensation at a dispersive rough event. Photo walks
also support separate wavelength branches sharing a microsurface stream. They can leave in
different media. The live denoiser receives the first boundary depth and its roughness.

## Rain on windows

With Wet surfaces on, look through a clear or dyed pane during rain.
Compare a windward face with the side under a roof. The exterior test
reads the column 9/16 of a block along the outward normal. This reaches
beyond a centre pane as well as a glass block. The column summary can
miss a narrow overhang between sample centres. Snow, submerged faces,
solid contacts, tinted glass frames, ice and frosted materials keep their
existing interfaces. The wetness of porous surfaces can persist after
rain. The bead field needs active rain.

The [window field](../native/rain_glass.cuh) combines two sizes of pinned
beads and falling drops that leave thinning trails. Every cap has compact
support, with height and slope zero at the edge. The two lattices have
96 and 32 sites per metre. The moving fronts fall between 9 and 31 cm/s.
A common 64 s cycle makes a movie seek independent of preceding frames.
The exposure, dimensions, slopes and life cycles are artistic choices.
They approximate the visible result of water running down a surface.
There is no stored liquid volume, collision solver or mass transfer
between neighbouring drops. For background on the phenomenon see
[Kaneda et al.](https://home.hiroshima-u.ac.jp/kin/publications/CA93/wdroplet.html)
and [Tatarchuk](https://advances.realtimerendering.com/s2006/Tatarchuk-Rain.pdf#page=51).

A ray arriving from air meets a curved air–water interface followed by a
flat water–glass interface. A ray leaving the pane sees them in reverse.
The two surfaces coincide in position. Each has its own Fresnel coin and
wavelength-dependent index. Internal reflections can continue until the
ray emerges on either side. Only a net transmission changes the medium
stack. This neglects the tiny lateral walk, absorption in the drop and
interference. See [Guo, Hašan and Zhao](https://projects.shuangz.com/layered-sa18/layered-sa18.pdf)
for background on position-free layer sampling.

### Keeping grazing paths reversible

The collapsed model needs a bijection at each tilted face. Retaining the
same angle offset all the way to the edge can send a ray through the
wrong side. The mapping for open water also performed poorly here.
Repeated reflections between the same two local normals compressed a
band of directions into the rim. In a two-sided furnace with a tilted cap,
roughly 2.5% of first-trial paths died in the long tail and the glass-side
flux estimate reached only 0.974 in 1.1 million samples.

Keep the direction along the common tangent. In the perpendicular plane,
measure angle θ from the geometric normal. In the central interval
|θ| ≤ a, use F(θ) = θ with a = atan(5/8). Beyond it extend F as an odd
function with F(θ) = a + cos²(a) (tan θ − tan a) on the positive side.
Translate F by the signed angle between the planes, then invert F.
Thus both directions of the map preserve the exact Snell solution in
the common central region. At larger angles the direction changes.
For θ mapped to ψ the projected Jacobian is

    H = cos(ψ) F′(θ) / (cos(θ) F′(ψ)).

It tends to one at both ends of the chord. Light transport multiplies
by the product of the entering and inverse exiting Jacobians. Camera
radiance uses the squared incident-to-exit index ratio. The projected
cosines of internal delta events cancel in the path MIS recurrence.
The finite wet patch replaces the straight slab connection locally.

[Native checks](../tests/native/rain_glass.cpp) cover 229,376 angles,
including the two joins. On the CPU, maximum axial direction error against
two ordinary Snell refractions was 1.2e-7, and round-trip error was 6e-7.
The normal-incidence reflection estimate was 0.024380 against 0.024464
from the infinite planar series. With radiance proportional to index
squared on each side, normalized energy and its first cosine moment
should be 1 and 2/3. Both runs below used 550,000 incoming rays per side.

| Cap gradient | Air flux | Glass flux | Air moment | Glass moment |
| --- | ---: | ---: | ---: | ---: |
| (0.45, −0.18) | 0.999381 | 1.000754 | 0.665913 | 0.667192 |
| (0.625, 0) | 0.998827 | 0.999973 | 0.665851 | 0.666619 |

Use [PaneRainTest](../tests/PaneRainTest.java) for the finite lamp and
[the cabin shot list](../tools/qa/shots/shots-rain-glass.txt) in an
independent coast save to check scale and appearance.

### A window between the eye and a falling particle

The path tracer already sees the scenery behind a pane. Airborne rain
and snow use a separate detector. A straight visibility test stopped
them at the first glass face, even in a house with an unobstructed
view. The [window projection](../native/streak_window.cuh) solves the
lateral displacement of a ray through one plane-parallel slab and
differentiates it for a moving particle. It then checks all three
segments, including the new hits on the pane, and evaluates interface
loss, coverage and coloured extinction. The original particle still
receives illumination at its physical position.

This layer uses the green refractive index. A rough boundary, a water
cap on the actual projected ray, a solid contact or another wall can
occlude the particle. It does not solve multi-pane paths or refract the
streak through a curved bead. The underlying image still traces those
materials. [PrecipitationTest](../tests/PrecipitationTest.java) checks
a sheltered interior with precipitation only beyond the outer face.
The integrated opacity behind a clear 61 cm test slab was 90.5% of
the open view for rain and 96.6% for snow. A wall behind it gave zero.
These ratios include projection changes and the detector response.
They are specific to this test view.

## A thin rain layer

For coverage $a$, the diffuse, wood, pile or leaf response under the
film is multiplied by

$$
1-a+a[1-F(|n \cdot v|,\eta)][1-F(|n \cdot l|,\eta)].
$$

The outer reflection has its own GGX distribution and an additional
factor $a F(|v \cdot h|,\eta)$ for half-vector $h$. Use the two linear
polarizations of the dielectric Fresnel equations with equal weights.
The RGB estimate uses the green-band water index. A spectral walk with
water dispersion samples the index at the current wavelength. The
`index` extension applies to both crossings and the outer reflection.
The sampling density is shared by the wavelengths.

Apply this interface once to the mixture of substrate and pile. A
dispersive camera path can have four different arrival directions after
reconnection. Each has its own microflake return and two film crossings.
The implementation keeps the uncoated terms until it knows the index.
This avoids dividing by a nearly zero transmission at a grazing angle.

Foliage uses a fractional wet area based on leaf inclination, local
wetness and two scales of variation fixed in world space. Only exposed
top faces catch this coating. The underside and upper side of leaves
represented by a face share that coverage. The estimate preserves
the dry pigment and the measured transmission split. It omits standing
water, refraction inside individual beads and interreflection between
the film and the wax. Snow progressively masks the layer.

## Block models

The game draws some cuboids separately from the block mesh. A capture
now asks the vanilla model renderer for those faces, shading them with
the game's actual textures and UVs. The following are artistic defaults.

| Model | Main finish | Small parts |
| --- | --- | --- |
| Chest and trapped chest | Pine, 20% fibre contribution along U | Iron latch, roughness 0.36 |
| Ender chest | Textured matte | Iron latch |
| Bed | Cotton, 75% pile coverage | Pine legs |
| Bell | Gold, roughness 0.39, as a warm metal approximation | Shared finish |
| Decorated pot | Brick pigment | Shared finish |
| Shulker box | Textured matte | Shared finish |

Chest latches and bed legs have two adjacent face edges at most
4.5 model texels long. Use edge lengths so a rotating lid keeps its
material. Custom geometry with different proportions can defeat this
heuristic. A part can be reassigned in
[a Fabric extension](extensions.md#change-a-finish-on-a-block-model).

The trailing material word of a cutout face stores the metal and
smoothness in the two high bytes and the marker `0x5a04` in the low
two. This selects the same conductor data as generated metal textures.
The native and host paths both decode the word. It avoids baking
any material into shared entity-atlas pixels.

## Checking changes

Run the native tests in [tests/native](../tests/native) with C++17 and optimization enabled.
`leaf.cpp` checks both hemispheres and the spectral budget.
[`LeafOpticsTest`](../tests/LeafOpticsTest.java) measures both sides and both
densities on the GPU at half-nanometre intervals with two pack reflectances.
`materials.cpp`, `rough_boundary.cpp`, `brushed.cpp`, `coating.cpp` and `diffusion.cpp` exercise energy, sampling
density and domain boundaries. The anisotropic furnace includes grazing views, smooth and
rough finishes and an independent hemisphere quadrature. `BrushedMetalTest.java` rotates
one of two axes, with a fixed camera, a black environment and an off-axis key. Compare the
linear responses before tone mapping. [Extension tests](extensions.md) also run headlessly.
