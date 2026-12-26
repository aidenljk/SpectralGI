# Film Desk

Develop an existing SpectralGI film with the renderer's own CPU display path. The
viewer never starts Minecraft or submits a new render. It reads local images with
the public [FilmImage](../../../src/main/java/dev/spectralgi/FilmImage.java),
[SceneSnapshot](../../../src/main/java/dev/spectralgi/SceneSnapshot.java) and
[graphics program](../../../docs/extensions.md) interfaces. This is an external
tool. It does not change the mod or require the Fabric game libraries.

## Start

Use the Python setup from the repository, a JDK 21 or later and a complete local
SpectralGI JAR with processing libraries for your platform.

```powershell
python tools/film/desk/run.py
python tools/film/desk/run.py .\spectralgi\renders\harbour --lang zh
python tools/film/desk/run.py --library .\spectralgi\renders --copies .\proofs
```

Pass `--jar PATH` to select another build. Repeat `--library` for additional
directories. The menu scans one level each time it opens and lists folders with
`render.txt`, `beauty.exr` and `final.png`. Wait for a job to finish before opening
it. The reader checks recorded lengths of the layers it needs. A complete hash
or sample count audit belongs to the render queue.

## Working with a film

- Open a render folder, `render.txt`, `final.png` or a SpectralGI RGB EXR.
  A folder selects the first available layer in the order `composite.exr`,
  `denoised.exr`, `beauty.exr`. A declared missing or truncated primary layer is
  an error. To inspect a surviving layer, open the EXR itself. The viewer never
  adds weather twice. It cannot read arbitrary compressed or multipart EXRs.
- The initial gain comes from the receipt. An isolated EXR starts at unit gain
  unless you supply a view. Drop the original `.sgscene` for lens effects,
  camera settings or embedded display code. Queue folders can discover the
  companion files saved alongside their plan. A mixed pack must match the
  recorded program if it is used to restore a display. Old queue files without
  a fingerprint require a pixel-exact PNG match for automatic pack recovery.
- Drop a post-only `.sgi` such as [shoulder.sgi](shoulder.sgi), edit it, then press
  Ctrl+R to reload. Changes to the sky, optics or path estimator require a fresh
  render. A failed read or invalid expression leaves the previous proof available.
  External OpenGL display shaders are unavailable in this process.
- Exposure is relative to the opening settings, in twelfths of a stop.
  Compare the perceptual and legacy displays and switch the light look.
  The EV slider debounces quick changes. Saving is disabled while work is pending.
- Press **C** to compare the saved PNG on the left with the new development on the right.
  Drag the divider or Shift-click to reposition. **Esc** shows the development.
  The readout counts differing RGB pixels across the full frame. The mean
  absolute difference includes all three channels and all pixels.
- Scroll around the pointer, drag the image to pan, or press **0**, **1**, **2**
  for fit, 100% and 200%. The sample button cycles through squares of 1, 3, 9
  and 33 pixels. At the border the mean uses only pixels inside the film.
  Coordinates start in the upper left of the displayed image. Values come
  from the **linear EXR** on both sides, before exposure and post processing.
- The plot uses log2 linear luminance with four bins per stop and square-root
  counts. The visible range is −16 to +8 stops. Darker and brighter values
  occupy the two end bins. Negative channels are retained, including in the
  reported mean and peak Y. **H** marks the developed PNG's endpoints. Pink
  indicates at least one 255 channel. Blue indicates all three channels are
  zero. The counts cover the entire development even when zoomed or split.
  A saturated display code alone cannot establish loss of scene radiance.
- Press **R** to restore the initial layer, exposure and display settings.
  **Ctrl+O** opens a film. **Ctrl+S** saves a new full-size PNG with a
  `SpectralGI` text chunk recording the layer, exposure, EV steps, display mode,
  light look, post identity and reference pixel count. Keep the film, original
  view and packs to reproduce the result. Marks and UI overlays are excluded.
  No overwrite is allowed. Master EXRs, receipts and checkpoints remain untouched.

## Testing and distribution

Use a finished non-black take with an exact reference, including any scene and
pack companions it needs. The test drives Swing offscreen. It checks the original
pixels, signed readout, interactive gestures, export metadata, invalid reloads
and asynchronous updates. The optional screenshots require new filenames.

```powershell
python tools/film/desk/run.py --test .\spectralgi\renders\harbour --lang en --screens .\proofs-en
python tools/film/desk/run.py --package .\build\film-desk.jar
```

The viewer JAR contains only classes in `dev.spectralgi.desk`. Launch with the
matching renderer on the same class path. Both paths are required.

```powershell
java -Xmx3g --enable-native-access=ALL-UNNAMED -cp ".\build\film-desk.jar;.\build\libs\spectralgi-0.5.0.jar" dev.spectralgi.desk.FilmDesk
```

The UI follows the JVM language by default. Use `-Dspectralgi.desk.lang=zh`
or `-Dspectralgi.desk.lang=en` for an explicit locale. The script uses a
temporary class directory. `SPECTRALGI_NATIVE_CACHE` can share the renderer's
native cache between launches.
