# Optical data

The numbers in [conductors.csv](conductors.csv) are the samples bracketing 360–830 nm from the
[refractiveindex.info database](https://github.com/polyanskiy/refractiveindex.info-database/tree/e6d15e364f70de1cad8a96a20f75689f2fba8b21/database/data/main)
([CC0 1.0](https://refractiveindex.info/about), M. N. Polyanskiy, [Scientific Data 11, 94](https://doi.org/10.1038/s41597-023-02898-2)).
Each row contains wavelength in micrometres and dimensionless real index and extinction coefficient.
The source files are under each element’s `nk` directory.

| Elements | File | Source |
| --- | --- | --- |
| Au, Cu, Ag | Johnson.yml | [Johnson and Christy, 1972](https://doi.org/10.1103/PhysRevB.6.4370) |
| Fe, Cr | Johnson.yml | [Johnson and Christy, 1974](https://doi.org/10.1103/PhysRevB.9.5056) |
| Al | Rakic.yml | [Rakić, 1995](https://doi.org/10.1364/AO.34.004755) |
| Pb, Pt | Werner.yml | [Werner et al., 2009, REELS](https://doi.org/10.1063/1.3243762) |

Run `python tools/materials/bake.py --check` to verify the frozen tables or omit the flag to rebuild.
The bake resamples n and k every 5 nm, computes the cosine-weighted average Fresnel reflectance for
multiple scattering, and integrates the angular RGB approximation for live views. Original measurements
are sparser than the table. Each wavelength interpolates n and k before evaluating Fresnel.

Rough metals use a reciprocal approximation to multiple scattering inspired by
[Kulla and Conty, SIGGRAPH 2017](https://blog.selfshadow.com/publications/s2017-shading-course/imageworks/s2017_pbs_imageworks_slides_v2.pdf).
The directional loss table uses the renderer’s correlated Smith visibility function. It is independent of
the optical constants. The optical constants describe bare metal. Oxide, dirt, roughness, relief
and the mapping of game colours to tarnish are artistic approximations.

## Immersed surfaces

The LabPBR green channel specifies normal incidence in air. A ray arriving through water, glass or
ice evaluates the actual incident medium. The measured conductors use the complex index divided
by the exterior index, including the wavelength-dependent index supplied by a graphics pack. The
live RGB approximation tabulates each host separately and uses the integrated mean for the rough tail.
For a metal specified only by its F0 colour, n and k are underdetermined. Immersion uses the midpoint
of [Gulbrandsen's edge-tint range](https://jcgt.org/published/0003/04/03/) as an explicit approximation.

For dielectrics, let `R` denote the authored F0, and `n` the incident index. The relative index used
by the microfacet boundary and its directional energy integral is

```text
eta = (1 + sqrt(R)) / ((1 - sqrt(R)) * n)
E(v) = integral( GGX(v,l) * Fresnel(v.h, eta) * |n_s.l| d omega_l )
T(v) = 1 - E(v)
A = 2 * integral( T(mu) * mu d mu, mu = 0..1 )
f_d(v,l) = diffuse * T(v) T(l) / (pi * A)
```

The reciprocal diffuse term spends the directional energy left by the specular lobe. It shares the
same support and normalized proposal mixture between both ends of a path, including when some
wavelengths reach total internal reflection. This is a surface model with an effective diffuse albedo.
It does not resolve the pigment grains or multiple refractions inside individual pores. A submerged
surface has no additional air-to-water wet coat.

[The directional table](../../native/fresnel_lut.h) is integrated from 1,024 visible normals per
sample, once per process. Logarithmic roughness spacing resolves smooth materials. An additional
angular transform resolves the grazing and critical lobes for relative indices below one. GPU
workers interpolate a clamped CUDA 3D texture and CPU workers interpolate the original samples.
The normal-incidence guides and lobe probabilities use a representative wavelength only.
Ordinary air-side dielectric shading retains the Ashikhmin–Shirley model.

[The numerical test](../../tests/native/dielectric.cpp) independently integrates the GGX lobe
and the interpolated return term. [ImmersionTest](../../tests/ImmersionTest.java) checks the
actual shader, material atlas, customized index, CPU and GPU paths.

## Coated conductors

[thin_film.cuh](../../native/thin_film.cuh) evaluates s and p waves independently at the
microfacet angle. The external medium and layer have real indices. The opaque half-space
has complex index n + i k, with non-negative k. A single lossless layer is coherent and
the incident light is unpolarized. Phase uses physical thickness and the sampled vacuum
wavelength in nanometres. The implementation uses the tangential-field transfer matrix,
a series for sin(delta)/q at the critical angle and a common cosh scaling in the evanescent
region. This permits a thin gap to couple to a conductor above the critical angle.

The direct term is angle-resolved. The rough multiple-scattering approximation also needs
the cosine-weighted hemispherical mean of that response at each wavelength. Piecewise
eight-point Gauss quadrature resolves the propagation and evanescent intervals separately.
The model mixes complete bare and coated responses by covered area. It does not transport
polarization between bounces or model absorption inside the film.

[thin_film.cpp](../../tests/native/thin_film.cpp) cross-checks independently composed complex
interface amplitudes in double precision and dense angular integrals. The [end-to-end
test](../../tests/SpectralFilmTest.java) uses a spatial tag under white illumination, checks
uncoated identity and changes the detector after transport. See [the pack guide](../../docs/extensions.md)
for the two optical hooks. See also [Byrnes, Multilayer optical calculations](https://arxiv.org/abs/1603.02720)
and [Belcour and Barla, thin-film iridescence](https://doi.org/10.1145/3072959.3073620).

## Microflake layer

Run `python tools/materials/sheen.py --check` with NumPy to reproduce the
directional energy fit. Omit the option to regenerate `native/sheen_energy.cuh`.
The independent two-dimensional furnace is in `tests/native/sheen.cpp`.
See the [pile model and assumptions](../../docs/materials.md#wool-carpet-and-pile).

## Paired leaf measurements

To verify the [leaf tables](../../docs/materials.md#backlit-leaves) against
[Hovi and Rautiainen 2022, version 1](https://doi.org/10.17632/nvgjcn5nsx.1)
run this from the repository root, choosing a scratch archive path.

```sh
python tools/materials/leaves.py ../nvgjcn5nsx-1.zip --fetch --check
```

The download is optional with a local copy. The generator checks the hashes of
the five input files in memory. It selects 216 sample pairs and takes separate
medians of reflection and transmission on the 1 nm grid. Omit `--check` to
write `native/leaf_data.h` and the `leaves.csv` and `leaves.txt` resources.
Keep the numeric identifiers in sync with `LeafOptics`. The header also contains
an observer-weighted RGB approximation for live previews. Provenance, sample
dates, excluded needle carriers and licence information are in
[leaves.txt](../../src/main/resources/assets/spectralgi/leaves.txt).

`Headless inspect` reports assigned profiles on captured quads before texel
masks. [LeafOpticsTest](../../tests/LeafOpticsTest.java) checks the sampled
lobes while [leaf.cpp](../../tests/native/leaf.cpp) checks reciprocity and
energy over the wavelength range.

## Glacier ice

The [two-flux model](../../docs/materials.md#finite-ice-and-snow) uses
[Cooper et al. (2021)](https://doi.org/10.5194/tc-15-1931-2021) data
from [PANGAEA](https://doi.org/10.1594/PANGAEA.930278), CC BY 4.0.
Download [Table A2, layer A](https://doi.pangaea.de/10.1594/PANGAEA.930270?format=textfile)
and [Table A1, layer B](https://doi.pangaea.de/10.1594/PANGAEA.913508?format=textfile)
as UTF-8 tab-delimited text. Keep the PANGAEA header and original precision.

```
python tools/materials/glacier.py 930270.tsv 913508.tsv --check
```

Omit `--check` to regenerate [the table](../../native/glacier_data.h).
The converter verifies the wavelength, attenuation and absorption columns
before use. All wavelengths are in nm and coefficients are in inverse
metres. Keep every knot from 360 nm through the end of each series.
From 601 to 700 nm for layer B, hold the scattering coefficient at its
600 nm value and continue absorption with the scaled layer A curve
matched at 600 nm. Above 700 nm both layers use the 700 nm coefficients.
These extensions are not field measurements. See the [redistribution
credits](../../src/main/resources/assets/spectralgi/glacier.txt).

## Pure ice in surface snow

Download the [Warren and Brandt (2008) ASCII table](https://atmos.washington.edu/ice_optical_constants/IOP_2008_ASCIItable.dat)
from the [authors' optical constants page](https://atmos.washington.edu/ice_optical_constants/).
Keep the original bytes. The converter checks the input SHA-256 and
samples the complex index from 360 to 830 nm at 10 nm intervals. It
interpolates the optical constants across gaps and converts the imaginary
part to absorption in inverse metres. It does not fit the coefficients to
a Minecraft texture.

```
python tools/materials/ice.py IOP_2008_ASCIItable.dat --check
```

Omit `--check` to regenerate [ice_optics_data.h](../../native/ice_optics_data.h).
See [Warren and Brandt, 2008](https://doi.org/10.1029/2007JD009744)
for the compilation and [surface snow](../../docs/materials.md#powder-on-a-substrate)
for the mass and grain-size model.

## Lateral spread in a slab

[slab-walk.cpp](slab-walk.cpp) samples collisions in a homogeneous layer
under normal incidence. It conditions on a first collision, traces internal
Fresnel reflection, and keeps the same 1 m radial support as the renderer.
It uses the two-flux data for calibration, with absorption $K/2$ and
reduced scattering chosen to match the large-distance attenuation.
Sweep the Henyey–Greenstein asymmetry parameter to assess sensitivity
to an unknown phase function.

```sh
g++ -std=c++17 -O3 -DNOMINMAX tools/materials/slab-walk.cpp -o slab-walk
./slab-walk 131072 0 1 8912551
./slab-walk 131072 .76 1 8912551
./slab-walk 196608 .78 1 7410193 1
```

Arguments give the number of photons per case, asymmetry, validation
grid switch, seed and an optional thin-layer switch. The validation grid covers 396, 508 and 616 nm,
five ice thicknesses and two snow thicknesses. Deep snow transmission
is too rare for the chosen sample count. The two exit counts precede
weighted mean radii and the estimated probability that an independently
drawn transmitted radius exceeds a reflected radius. Identical profiles
predict one half. Integrating the conditional branch density yields the
prediction in the next column.

At 131,072 photons per case the mean absolute error in this probability
over 36 cases was 0.00429 at $g=0.76$ (0.2530 for equal radii distributions).
The worst error was 0.01531. The reversal in the thin limit raises the
isotropic error to 0.03281, compared with the earlier 0.0131 at 65,536 photons.
The fifth argument selects a denser optical-thickness sweep. On that grid
the 55 mixed-exit cases at 430, 579 and 677 nm gave errors of 0.00431,
0.00306 and 0.00210 for $g=0.66,0.78,0.93$ respectively (196,608 photons).

### Radius distribution of finite ice

Ordering alone leaves the spatial scale undetermined. The ordinary
[normalized diffusion profile](https://www.seanet.com/~myandper/abstract/memo1504.htm)
has a fixed shape per material and wavelength. For verified ice shells
[slab-radius.cpp](slab-radius.cpp) fits a different CDF on 12 thicknesses
and 5 wavelengths for each of the two ice profiles. It projects the
reference CDF on a convex combination of one truncated exponential draw
and the maximum of two draws. It minimizes the weighted squared CDF
difference on a logarithmic grid, with weights proportional to the square
root of the bin width. The $g=0.86$ assumption is motivated by the
[bubble scattering model for Liaodong Bay](https://doi.org/10.1029/2010JC006756).
That value is uncertain for these Greenland profiles.

```sh
g++ -std=c++17 -O3 -pthread -DNOMINMAX tools/materials/slab-radius.cpp -o slab-radius
./slab-radius 5 > candidate.h
g++ -std=c++17 -O3 -pthread -DNOMINMAX tools/materials/slab-check.cpp -o slab-check
./slab-check .79 131072 3
```

Compare the generated table with [slab_radius_data.h](../../native/slab_radius_data.h).
The calibration uses a fixed seed per cell independent of the worker count.
Rebuild the checker after replacing the table. It uses a separate grid
and seeds and reports both the integral of the absolute CDF difference
(Wasserstein distance, in millimetres for one metre per block) and its
maximum (KS distance). It measures the model under normal incidence
conditioned on at least one collision. Neither test validates absolute
transmittance or spatial scale against real ice.

Held-out comparison from `slab-check`, 98 scenes per row and 131,072
photons per scene. The final column reports the largest CDF gap across
all radii and scenes for the fitted distribution.

| HG g | Mean W1 before (mm) | Mean W1 after (mm) | Mean KS before | Mean KS after | Worst KS after |
|---|---|---|---|---|---|
| 0.66 | 60.57 | 4.00 | .153 | .017 | .034 |
| 0.79 | 60.80 | 3.42 | .156 | .012 | .025 |
| 0.93 | 60.91 | 3.81 | .159 | .018 | .036 |
| 0 | 57.33 | 11.27 | .128 | .059 | .094 |

See [finite ice and snow](../../docs/materials.md#finite-ice-and-snow)
for the branch weights and energy tests.

## Oblique light in ice

```sh
g++ -std=c++17 -O3 -pthread -DNOMINMAX tools/materials/slab-angle.cpp -o slab-angle
./slab-angle 49152 .78 495462
./slab-angle 49152 .93 712315
```

[slab-angle](slab-angle.cpp) tests 180 combinations per anisotropy.
Use the two ice profiles at 423, 573 and 672 nm, six depths from 7.8125
to 168 cm and five angles with external incident sine from zero to .974.
The calibration used 540 nm and g = .86. Each row below reports errors
of first azimuthal moments before and after applying the
[directional factor](../../docs/materials.md#directional-spread-in-ice).
The three angles are between incident propagation and displacement,
displacement and outgoing propagation, and the two propagation directions.
The underlying photon walk supplies radius, side and polar angles in both
estimates. This isolates angular errors from the radial fit and slab albedo.
Exclude unscattered rays and displacements beyond the supported radius.
Compute the absolute error of each mean cosine separately for each
case and side with at least 100 units of surviving weight. Average these
errors with weights proportional to escaped flux.

| g | Exits | Incident to displacement | Displacement to exit | Incident to exit |
|---|---|---|---|---|
| .78 | All 350 | .17271 → .01963 | .20454 → .02440 | .01535 → .00598 |
| .93 | All 350 | .17076 → .01921 | .20146 → .02298 | .01676 → .00559 |
| .78 | Far side, depth > .5 m, 50 | .02710 → .01271 | .03186 → .01142 | .01134 → .01163 |
| .93 | Far side, depth > .5 m, 50 | .02528 → .01407 | .02978 → .00992 | .01057 → .01087 |

The remaining correlation of the two directions is slightly worse on
the far side of thick ice. The fixed angular basis ties this moment to
the other two. It cannot fit them all independently.
[ice_direction.cpp](../../tests/native/ice_direction.cpp) also checks
reciprocity, non-negativity, integrated flux and the conditional mixture.

## Inspect a resource pack before loading a world

[inspect_pack.py](inspect_pack.py) needs Python 3.10+ and its standard
library. Use a Java Edition 1.21.1 pack ZIP with `pack.mcmeta` at its
root. The script reads PNG headers, JSON metadata and model references
without extracting the ZIP, decoding pixel planes or starting Minecraft.
Run from the repository root.

```powershell
python -B tools/materials/inspect_pack.py Garden.zip
python -B tools/materials/inspect_pack.py Garden.zip --budget 48 --atlas 1024 512
.\tools\Inspect-Pack.ps1 Garden.zip -Budget 48 -Log .\latest.log -English
python -B tools/materials/inspect_pack.py Garden.zip --budget 48 --log latest.log --json
```

The PowerShell wrapper accepts `-Python` or `SPECTRALGI_PYTHON` and
prints a Chinese summary by default. Use `--zh` with the Python tool for
the same summary. With `--log` supply the log from the same resource
stack and budget. The last block stitch gives its actual dimensions.
The reported full-size source count, smallest tile size, slot count and
whole MiB capacity are independent checks. The output contains no raw
log lines. Use `--atlas W H` for a hypothetical layout instead.

* `--budget` matches `-Dspectralgi.detailPoolMiB` at startup. Auto
  (`-1`) waits for 32 × 1024² eligible texels. A positive budget opts in
  smaller packs as well. A budget of zero keeps the original stitch.
  The script applies [the same whole-row arithmetic](../../src/main/java/dev/spectralgi/DetailLayout.java)
  as the live loader, including the 512 rows reserved for entities. A
  slot has the size of the smallest eligible texture. Four 256 px slots
  fit one 512 px texture. The actual occupied set changes as you move.
* A static 1024² tile with two RGBA companion maps is 12 MiB before page
  sharing. A 4096² animation with 1024² frames decodes to 64 MiB of RGBA
  but uses one 4 MiB frame in the colour atlas. These sums count texels.
  They omit packing gaps, stock assets, mip levels, geometry and scratch
  space. They cannot predict a total RAM footprint or frame time.
* `leaf_states` follows distinct models in variants or multipart entries.
  `leaf_overrides` also finds direct replacements such as
  `models/block/oak_leaves.json`. Parents can live in another namespace.
  Counts describe declarations in the ZIP. A reference to a vanilla
  parent outside the pack is normal. Follow up with a
  [capture check](../../examples/ginkgo/README.md#check-a-capture) for
  the actual rotated geometry, joints and material assignments.
* Only conventional `textures/block` PNGs in this one ZIP are considered.
  Pack overlays, filters, custom atlas sources, runtime model providers,
  shader displacement, other packs and the built-in asset layer can change
  the result. The script expects strict JSON. On a model parse failure it
  retains potential companions. Use `--keep-companions` to mirror
  `-Dspectralgi.keepCompanions=true`. It checks the IHDR and animation
  layout, leaving pixel validity to the game.

Run `python -B -m unittest discover -s tests -p 'test_inspect_pack.py'`
to cover thresholds, companion maps, animation, parent links, layout,
log comparison and malformed headers.
