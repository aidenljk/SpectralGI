# Kiln

Two small Fabric extensions share a palette. **Celadon** embosses flower stamps
in porcelain. **Lantern Pool** cuts three reeds out of the light on a paper
shade. The examples use the same material code in the game and in two original
scenes built with the public Java API. No world download is required.

## First render

From the directory containing `examples` and `mod` (or the source checkout
after a build), use Python 3.10+ and a JDK 21 or newer. The build uses the
Python standard library. Rendering uses the mod's native Windows GPU backend.

```powershell
python -B examples/kiln/gallery.py out/kiln --flat --render both
```

Use a fresh output directory each time. If necessary, append
`--jar path/to/spectralgi-0.6.0.jar --jdk "C:\Program Files\Java\jdk-21"`.
Without `--render` the script only compiles and prepares the assets, including

* `celadon.jar` and `lantern-pool.jar`, compiled independently against the mod
* `Kiln.zip`, six original colour textures, and `garden.txt`, a shot script
* `smooth/tea.sgscene` and `smooth/pond.sgscene`, with a matching `flat` pair
  when requested

With `--render` the prints are in `out/kiln/spectralgi/renders/{tea,pond}/final.png`.
The defaults are 1280 × 720 and 64 samples. The first photo may spend a few
minutes compiling OptiX programs. For a larger print, use a new output folder
and add `--size 3840x2160 --samples 1024`. The scene contains the finished maps,
camera and sky program. You can render again with only the mod on the class path.

## Three small edits

1. In [Celadon.java](../celadon/Celadon.java), change the `INK` instance's
   `relief` from `.024f` to `0f`. Leave the source colour alone. Render `tea`
   again and compare the flower's highlight on the near rim. The same graph
   bakes a separate glaze for the cyan vase.
2. In [LanternPool.java](../lantern-pool/LanternPool.java), change `PEACH`'s
   `power` from `.18f` to `.32f`. Render `pond` again. Look at the second lantern,
   the pattern on its face and its reflection below. Only the bright portion
   emits. The silhouette and case still receive light.
3. Compare the two versions of `tea`. [Studio.java](Studio.java) turns a profile
   around a vertical axis. The smooth version stores a normal in every corner
   using `VertexNormals.pack`, then marks the face with `VertexNormals.material`.
   The flat version has the same triangles, UVs, light and lens. To render
   the flat copy from the package root, use

```powershell
$jar = (Resolve-Path 'mod/spectralgi-0.6.0.jar').Path
Push-Location out/kiln
try {
    java --enable-native-access=ALL-UNNAMED -cp $jar dev.spectralgi.Headless photo flat/tea.sgscene facets --size 1280x720 --samples 64 --integrator path --denoiser oidn --look on --exposure captured --focus 3.1 --f-stop 1.25
} finally { Pop-Location }
```

The moon window uses a 19.5° vertical field of view and a 0.52° lunar diameter.
The window, mountains and lanterns are geometry. `TWILIGHT` colours the sky.
The light comes from the same sky, disc and lamps as the reflections.

## In a game

Use a separate Fabric 1.21.1 instance with the matching SpectralGI build.
Put either or both example jars in `mods` alongside SpectralGI, place `Kiln.zip`
in `resourcepacks`, and enable it. Put cyan and blue terracotta beside water
and add yellow and orange terracotta after dusk. The lamp extension enables
natural water and wind waves in the Overworld. Removing its jar restores the
underlying environment. Existing authored LabPBR maps take priority over the
examples on their respective planes.

`--pack-size 1024` increases the in-game artwork resolution. The standalone
studio deliberately samples the palette at 128 × 128. The optional
`garden.txt` is for the repository's disposable shot harness. It changes
blocks, camera and time in the test world. Keep it out of personal saves.

## Verify materials in captured scenes

Use the shot harness on **fresh, disposable copies** of the same test
world. For the 1024 pack, keep `Kiln.zip` active and capture `paper` in
four separate runs with these example extensions enabled, in order.

1. Neither extension, to get the unmodified companion planes
2. `celadon.jar`
3. `lantern-pool.jar`
4. Both together

An optional fifth run uses both extensions and requests high resolution
tiles with `-Dspectralgi.detailPoolMiB=96 -Dspectralgi.detailRadius=0`.
Save the captured snapshots under distinct names. From this directory,
set `$jar` to the SpectralGI jar and `$kit` to the generated Kiln directory.
Use the paths to your own captures in the following PowerShell example.

```powershell
$cp = "$jar;$kit/celadon.jar;$kit/lantern-pool.jar"
java -Xmx2g -XX:MaxDirectMemorySize=2g -cp $cp VerifyGarden.java "$kit/Kiln.zip" `
    base.sgscene celadon.sgscene lamps.sgscene both.sgscene streamed.sgscene
```

Omit the last argument for a four-run comparison. The checker looks up
each tile by its actual colour pixels, checks that placed tiles are used,
calls the two providers independently, and compares every packed normal
and specular texel. The fifth capture must use promoted tiles. It can omit
green terracotta because this set has none. This checks atlas contents.
Inspect the rendered shots separately for highlights and silhouette quality.

## Try a new glaze

The blue band on the tea bowl is one material instance. The eight
flower stamps share the same texture triplet. The 96 smooth quads on
that band reuse the full tile. Other swatches keep their existing
128 px samples. Two strips of rice paper outside the picture reflect
on the bowl, making the width of the highlights easy to compare.

Run this from the source root. Supply `--jar` if the mod lives elsewhere.

```powershell
python -B examples/kiln/gallery.py out/indigo --pack-size 1024 --glaze 0.23 0.012 --render glaze --size 1440x810 --samples 256
```

Start with `--glaze 0.12 0.024` for the original finish. The first
parameter is roughness (0.08 to 0.65). Increase it to soften the
reflection. The second controls a height field used for tangent normals
(0 to 0.08). Set it to zero to keep the painted design on a smooth
surface. The silhouette stays the same.

- `glaze/Glaze.zip` is an independent resource pack for blue terracotta.
  Enable it above Kiln if using both. Its colour, specular and normal
  maps are ready to use. It works without the example extensions.
- `glaze/bowl.sgscene` contains the same material and the close camera.
  Reload it with focus 0.94, f/5.6 and a 36 mm sensor.
- `spectralgi/renders/glaze/final.png` is the optional photograph.
  Omit `--render glaze` to build only. Using `--render glaze` without
  `--glaze` selects the original finish. `--render both` still means
  the full tea table and pond. `--flat` affects that pair.

Follow [GlazeStudy.bake](GlazeStudy.java) to see how an instance is
made from the graph in [Celadon](../celadon/Celadon.java). Change the
two parameters on the instance before calling `bake`. The atlas layout
and the resource pack writer both use the same packed arrays. The
surface normals on the lathed mesh describe the pottery. The tangent
normal map adds relief at the scale of the flowers.
