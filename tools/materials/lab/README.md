# SpectralGI material lab

Check a material or a lamp expression against the same surface without a pack.
The lab uses the public Java pack compiler and a small, independent Windows x64 CPU library.
It needs a built SpectralGI jar, JDK 21 or later, Python 3.10+ and the MinGW-w64 compiler
from the renderer build. It does not start Minecraft, initialize CUDA or write a game config.

Run from the repository root.

```powershell
python tools/materials/lab/run.py --test
python tools/materials/lab/run.py --package "build/lab" --test
python tools/materials/lab/run.py --client "build/lab" examples/packs/temper.sgi
python tools/materials/lab/run.py --client "build/lab" --lang zh
```

`--package` requires a new folder. The client consists of `material-lab.jar` and
`material-cpu.dll`. Keep them together and use trusted builds. The lab can run separately
from the release renderer, even on a machine without an RTX card. Select the matching mod
with `--jar`. The compiled helper uses the build's material tables and graphics archive
format. Rebuild both projects when those change. Do not install the lab in `mods`.

## Inspect an effect

- The default view uses iron and [temper.sgi](../../../examples/packs/temper.sgi). Click a
  point to measure it. Turn on **Compare** and drag the divider. The original sample A is
  on the left. Both samples use the same geometry, light positions, base settings, detector
  and exposure. Each program can change both scattering and incident spectra.
- Open the program tab. Edit, then press **Ctrl+Enter** to apply. **Ctrl+Z** and **Ctrl+Y**
  undo and redo text edits. **Append** joins a second file with a separate scope. To combine
  a material and a lamp, start with the material and append a lamp using `source.z`.
  A syntax error keeps the previous image. Save writes a new file. Edits stay local.
- Studio controls change the fixture. They do not change the source text. For a transferable
  effect put the expression in the pack. Use the [stage definitions](../../../docs/extensions.md#stages-and-units)
  to choose the inputs. Check the rock or block in the game before shipping.
- The material selector has one neutral paint, 31 [measured substrate references](../README.md)
  and eight bare metal indices. Initial tints for a substrate come from its equal-energy
  observer projection, clipped for the RGB input range. The renderer retains its usual
  diffuse ceiling and pigment matching. A custom tint uses the same linear-light inputs.
  The metal tint starts at white. Roughness is perceptual. Water coverage sets the final
  coat fraction, without simulating outdoor wetting or absorption by the block's pores.
  Pile and grain share the same surface slot, so changing one clears the other.
- The view reports the active resolution and band count. A plus sign in the quality selector
  means the lab may promote a program to 471 wavelengths. Move the pointer along the plot
  to read a wavelength. The graph shows the key lamp spectrum, its projected BSDF response
  or total outgoing radiance. RGB below the graph is signed linear B from the 1 nm probe.
  Display EV affects the two PNGs only.

## Render and verify without a window

```powershell
python tools/materials/lab/run.py --client build/lab --render examples/packs/temper.sgi --material 230 --point .32 .34 --quality full
python tools/materials/lab/run.py --client build/lab --render examples/packs/brushed.sgi --material 234 --azimuth 38 --fill 25
python tools/materials/lab/run.py --client build/lab --render examples/packs/timber.sgi --material 6 --grain 62 --roughness 53
python tools/materials/lab/run.py --client build/lab --render --material 8 --water 46 --plane --append examples/packs/line-light.sgi
```

Use `--out` for the parent directory. Each invocation creates a new `material-*` folder under
that directory (default `build/materials`). `--point U V` specifies normalized image coordinates
from the top left, excluding 1. A point outside the sample fails a batch run.
For a replay pass the printed folder in place of a pack.

```powershell
python tools/materials/lab/run.py --client build/lab --render "build/materials/material-123"
```

The command validates the pack fingerprint, restores settings, renders to a new directory
and compares both PNGs and both CSV files byte for byte. Use the same client, platform and
JDK for a byte comparison. Changing a renderer, CPU math library or PNG encoder can change
the result. The original directory is left alone. Omit `--render` to reopen a comparison
in the editor. You can also pass its `material.properties` file. In the program tab use
**Open** on a single comparison directory or its properties file. Dropping either onto the
preview works too. **Reload** restores the whole comparison if it came from a saved
directory, including exposure, position, material and lights. Open `graphics.sgi` on
its own to keep your current studio settings. Append only accepts programs. An
incomplete or changed program fails validation and leaves the displayed comparison in place.
`--test --screens <new-folder>` writes UI proofs in both languages.

| File | Contents |
| --- | --- |
| `original.png`, `edited.png` | Display-mapped A and B with transparent background |
| `graphics.sgi` | Applied program. Studio settings are stored separately. |
| `key.csv` | Wavelength in nm and edited key lamp power in fixture units. A dark key produces zeros. |
| `probe.csv` | Six values at each wavelength. For each side, key power, BSDF times incident cosine in inverse steradians, then total outgoing radiance from all three lamps. |
| `material.properties` | Version, settings, probe pixel, actual bands and fingerprint. Written last. |

## Optical scope

The CPU kernel includes the renderer's [surface builder](../../../native/scene.cuh),
[spectral transport](../../../native/transport/material.cuh) and
[light program](../../../native/transport/radiance.cuh). The native boundary checks
the archive again. The following stages have an effect when their material is present.

- Both surfaces can use `tag`, `roughness`, `normal`, `bsdf`, `spectrum` and `illuminant`.
- A diffuse surface adds `albedo`, `f0`, `pigment`, `reflectance`, `grain` and `sheen`.
- A metal adds `anisotropy`, `conductor` and `film`.
- A nonzero water layer uses the water component of `index`, including dispersion.
  The manual fixture can put water over brushed metal. This experiment evaluates a
  separate isotropic outer reflection over the directional substrate. The in-game
  weather model skips wetting metals. A measured specular peak can exceed 1 per
  steradian. Do not interpret that directional value as an energy fraction.

The projection is orthographic along +Z toward the eye, with +Y up. The ball has unit
radius at (8, 64, 8). The plane spans two blocks per side about the same point.
Both use projected square UVs and planar X and Y grain axes. The silhouette uses the
centroid and coverage of an 8 by 8 subpixel mask. The probe and image share this position.
The material sees full daylight, a sun direction set to the key,
the selected water fraction as wetness and zero time, rain, thunder and wind.

Three collimated lights use the lamp branch of the renderer. The main direction starts
at (−43°, 34°) in azimuth and elevation. Azimuth turns from +Z toward +X. Other directions
are (105°, 18°) and (24°, −47°). White spectra have relative strengths 2.65, 1.72 and
0.65. The fill slider multiplies the latter two. For spatial expressions each source is
evaluated at a point four units from the centre facing the sample. There is no occlusion,
environment lighting, volume, subsurface displacement, indirect bounce, spatial texture,
camera aberration, sampling policy or post-processing pass. A light stage that selects
only daylight or sky has no effect here. Thin glints can fall between pixels.

For every lamp the lab weights its spectrum by the 1 nm CIE observer, using half weights
at 360 and 830 nm. Full mode evaluates scattering on the same grid. In the two preview
modes the renderer evaluates scattering at 24 or 64 knots, allocating more to bright,
sensitive intervals. The CPU preintegrates a local cubic interpolation basis against
the lamp and observer. Two-point interpolation handles boundaries and large spacing
changes. Spectral scattering, intrinsic reflectance, conductor, film and water index edits on
eligible materials promote both sides to the full grid. A picked point always uses
471 samples. Spectral structure below 1 nm and arbitrary discontinuities can still alias.
The lab is a numerical preview of a direct response. The in-game and offline integrators
sample continuous wavelengths and paths.

For display, the lab applies 2^EV, clips negative channels, maps each channel x to
`min(1, x (1 + x / 16) / (1 + x))` and encodes sRGB. Negative linear values can be
valid for narrow spectra. Use the numeric probe for comparisons.
