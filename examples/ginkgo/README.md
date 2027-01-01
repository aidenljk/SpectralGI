# Evening Ginkgo

A garden for Java Edition 1.21.1. Stand under a branch at sunset, then walk
down to the lanterns. The leaves on the tree, on the moss and in the pool
all use the same two painted textures and LabPBR maps.

## Visit the garden

Use a **new disposable single-player world** with commands enabled. Seed 37
of this generator replaces blocks in the Overworld at X 893–977, Y 151–179,
Z 786–874. Choose a flat world or an ocean with clear sky at that height.
Changing the generator seed can change the bounds.

1. Enable **one** garden resource pack above other packs. Start with 256
   pixels, use 1024 for close-ups. Use Fancy foliage. Keep this pack in the
   test profile because its blockstate replacements apply throughout a world.
2. Put `Evening-Ginkgo-Garden.zip` in the new world's `datapacks` directory.
   Open the world or run `/reload`. No commands run automatically.
3. In spectator mode in the Overworld, run `/function ginkgo:arrival`. Wait
   for terrain to load, then run `/function ginkgo:build` once. This builds
   the entire set and frames the pool. If a corner is missing, increase the
   simulation distance to eight chunks and wait at the arrival point.
4. Start at 55° vertical field of view and clear weather. Each camera moves
   the caller and sets the time. Use `/gamerule doDaylightCycle false` to hold
   the light still. For the night shots, use a full moon. The example uses
   a 3.2° disc. In an existing profile, check the diameter in Environment.

| Run `/function ginkgo:` followed by | View |
| --- | --- |
| `canopy` or `gilt` | Fan leaves lit from behind, with two sun elevations |
| `moon` | The moon between the gate lanterns before dawn |
| `bough` | The same moon under an overhanging branch |
| `crown` or `grove` | The silhouette of a whole tree and its neighbours |
| `roots` | The tapered trunk and its junction with the bank |
| `shade` or `fork` | Close views of the twig joints from below |
| `lantern` | The gate after sunset |
| `pool`, `ripple` or `drift` | The moss bank, the shallows and floating leaves |

## Find a break in the clouds

Capture a still with procedural clouds enabled. From this directory, use
JDK 21+ and set `$jar` to the absolute path of the SpectralGI jar. This
source-file example writes a new folder. Each number is a signed distance
in blocks along the captured wind, measured from the original cloud field.

```powershell
java --enable-native-access=ALL-UNNAMED -cp $jar CloudStudy.java moon.sgscene study -128 0 128 192 280
java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless preview study/wind192.sgscene trial.png --size 1280x720 --dlss quality --transport rgb --look on --exposure captured --frames 32
java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless photo study/wind192.sgscene print --size 3840x2160 --integrator adaptive --samples 1024 --denoiser oidn --look on --exposure captured
```

The lens, moon phase, illumination direction, clock, geometry and water
motion stay fixed. Cloud shadows and reflections follow the displaced sky.
The same offsets on a different day can frame a different patch of cloud.
Use `0` as a control and compare small steps around a promising opening.
Each variant contains a full copy of the scene. For a sequence with changing
wind direction, integrate the drift with `WindTrack` instead.

## Set the bank lantern

Capture `bough` with the default lamps. Watch the face of the nearest
lantern, the underside of the fan leaves and the bright stripe on the
water while changing the lamp. These commands also work on the cloud
variants above. Use a new output folder.

```powershell
java --enable-native-access=ALL-UNNAMED -cp $jar LampStudy.java bough.sgscene lamps 0 1 2 3 4
foreach ($n in 0,1,2,3,4) {
    java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless photo "lamps/lamp$n.sgscene" "lamp$n" --size 1600x900 --integrator adaptive --samples 128 --denoiser oidn --look on --exposure captured
}
```

`LampStudy` edits the captured quads of one lantern at (956, 156, 833)
before the renderer builds its light list. The other lights and camera
exposure stay fixed. Select 0 through 5 stops down from an emission of
14. The capture stores emission in quarter units, giving 14, 7, 3.5,
1.75, 1 and 0.5. The final two settings round up. The source file and
the Minecraft world stay untouched. If a pack replaces this lantern,
check the bounds and material guard in [LampStudy.java](LampStudy.java)
before adapting the example.

## Make a print with the lamp still lit

For the night shots, keep the bank lantern at full power to light the
leaves. Run a photo with EXRs, depth and the original exposure. The
following example takes the `print` output from the cloud study.

```powershell
java --enable-native-access=ALL-UNNAMED -cp $jar LanternPrint.java study/wind192.sgscene spectralgi/renders/print night.png
```

[LanternPrint](LanternPrint.java) reads the scene header, the denoised
film (or raw beauty) and the matching depth pass. A depth of zero keeps
the sky under the renderer's usual lunar exposure. For other rays the
example rolls off highlights before bloom, scaling all three channels
by the same amount. This includes the reflection on water. Add two
numbers, e.g. `0.8 0.65`, after the PNG filename to adjust the knee
in exposed luminance and the scale of the logarithmic shoulder. Larger
scales give brighter lamps. The light falling on a leaf and the original
EXRs never change.

This print is for single, stationary views with the built-in look. A
single depth per pixel can mix sky and geometry at defocused edges. It
does not separate individual emitters, undo a clipped input or restore a
custom post program.

## Build the packs

From this directory, use Python 3.10+, NumPy and Pillow. Only the resource
pack generator and tests require those libraries. Outputs must be new files.

```powershell
python -B canopy.py --size 1024 --pond --out Evening-Ginkgo-1024.zip
python -B garden.py --out Evening-Ginkgo-Garden.zip
python -B check.py
```

For a single sprig, omit `--pond` and place **one persistent oak leaf
directly on top of an upright log**. The base points down. Placing a leaf
in empty air will not grow a branch beneath it. The small pack keeps
naturally generated oak foliage intact. The full garden needs `--pond`.

## Adapt the trees

* `grove.py` grows a graph from the foundation up. Each limb records its
  parent in one of 18 directions and has one of three widths. Seven trunk
  widths form a central leader with a flared base. The six face properties
  of mushroom stems and brown mushroom blocks select the geometry. Alternating
  the block type keeps neighbour updates from changing these properties.
  Vertical dark oak wood closes the foundation.
* In `branches.py`, each persistent leaf type points towards a wooden joint.
  Birch, acacia, jungle and dark oak face north, east, south and west.
  Mangrove points up, oak down. Ordinary nonpersistent leaves keep their
  original models. Each sprig joins four tapered sticks and eleven double-sided
  cards. Each card rotates around the base of the painted stem. Both faces
  use the same footprint with opposite winding. The block's collision and
  interaction bounds stay unchanged.
* `spray` in `canopy.py` draws the veins, folds and connected alpha masks at
  128, 256, 512 or 1024 pixels. Lily pads and four-flower pink petals crop
  individual fans from these textures. Earlier flower stages stay intact.
* `layout` in `garden.py` builds the banks, trees, shrine and lanterns. Try
  `--seed 77` to vary the arrangement. Edit `CAMERAS` for another composition.
  The script prints the affected bounds before you install anything.

## Check a capture

`check.py` replays final block writes for seven seeds, follows the branches
to their foundations and checks every orientation, model and cutout.
For an in-game check, enable the matching garden pack, build in the test
world and capture the entire site to a `.sgscene` at the pool. With SciPy
and JDK 21+ available, compare its baked vertices against the actual ZIPs.

```powershell
python -B verify_capture.py $jar Evening-Ginkgo-Garden.zip Evening-Ginkgo-1024.zip pool.sgscene
```

This checks the exported geometry, including the position of every card
pivot and the model rotations that the game selected. It also checks the
materials on the leaf blades and woody supports. A capture missing a section
fails. The checker targets the original location and tile sizes.

For seed 37 the full garden has 1,137 rooted wood blocks, 2,796 sprigs,
30,756 leaf cards and 67,104 woody support faces on those sprigs. Vanilla
keeps the supports in the cutout layer. Sodium 0.6.13 and 0.8.15 can move
all of them into the solid layer. Both layouts are valid. A zero for
`unclassified` means that all leaf cards carry a leaf material. Use
`--geometry-only` to examine older scenes without accepting their materials
as a passing result.
For contributor QA, `python -B garden.py --shots garden.txt --installed`
writes commands for `tools/qa/shots.ps1`. Use `-FreshWorld` and a dedicated
QA save. The runner changes game rules in the test world.

## Follow a leaf to its trunk

The optional browser study reads the foreground tree in the `bough`
snapshot. Use the seed 37 garden and its matching resource pack. Capture
the full tree, including the lower trunk. Use JDK 21+ and Python with
NumPy, Pillow and SciPy. From this directory, provide an unused output
file name. The exporter runs on the CPU.

```powershell
python -B inspect_tree.py $jar Evening-Ginkgo-Garden.zip Evening-Ginkgo-1024.zip bough.sgscene branch.html
```

Open `branch.html` in a browser with WebGL 2. Start with **枝梢** and
turn on **标出四处接点**. A number counts the cards sharing each joint.
Drag to orbit. Zoom with the wheel, a pinch or the plus and minus controls.
Turn down **保留叶面** to expose the woody shoots and painted petioles.
Use the four views directly with `#fans`, `#twig`, `#arm` and `#tree`.

The exporter replays block writes, chooses the baked orientation, finds
each quad and remaps the actual UVs to tiles verified byte for byte in
the captured atlas. The trunk ends at its foundation. The garden around
it and the underground footing are omitted. This tree has 311 shoots with
3,421 leaf cards. Each card paints nine blades on one double-sided face.
A second channel records the reveal order from the stem to the rim. The
exporter checks four-way connectivity at every threshold, including the
bare petioles. That channel exists only in the study.

The viewer stores the model and textures in one file. It uses a simple
directional light and a shadow map to inspect the geometry. Use the
original scene for spectral lighting, depth of field and final colour.
