# SpectralGI: notes for coding agents and contributors

Path tracing for Minecraft 1.21.1 (Fabric, Windows x64, NVIDIA RTX): a real-time OptiX renderer with DLSS Ray
Reconstruction and an offline spectral renderer (photo / cinema) with bidirectional integrators.
`docs/devlog.md` is the dated history of every subsystem (decisions, measurements, rejected experiments): read the
relevant section before changing something. Reply to the maintainer in Chinese; code, comments, commit messages,
README and papers are in English.

## Layout
- `native/`: device code shared by the GPU (NVRTC) and CPU (MinGW + Embree) builds (`*.cu`, `*.cuh`), the JNI host
  (`host.cpp`, `offline.cpp`, `bidir.h`) and the DLSS bridge (`ngxbridge.cpp`, MSVC).
- `src/main/java/dev/spectralgi/`: the Fabric client mod. `src/main/resources/`: mod metadata, language files.
  `src/main/resources/native/` is build output (OptiX IR, PTX, DLLs) and ignored by git.
- `tools/`: `build.py` (everything), the per-step build scripts, `OpticsCheck.java` (GPU regression suite),
  `instance/` (development instance and launcher), `qa/` (scripted in-game shots), `promo/`, `bench/`.
  `promo/showcase/`: promo scenes modelled in code and baked headlessly from vanilla block models (no game),
  with camera tracks and render scripts (see its README; `*.sh` render on rented Linux GPUs, built by
  `tools/build-linux.sh`).
  `film/`: the three films (see its README): shot scripts for the in-game director (`Film.java`), `shoot.py`,
  the editor `cut.py`, `microfilm.py`, `promo.py`, `tech.py` with the browser-drawn walkthrough in `tech/`, `site.py`.
- `tests/`: headless Java test programs, `native/probe.cpp` (CPU build of the device code), `shaderpacks/` (test packs).
- `local.properties` (not in git, see `local.properties.example`): `deps`, `instance`, `qaGame`, `data`, `jdk`, `gxx`.
  Python tools read it through `tools/sgienv.py`, PowerShell tools through `tools/Env.ps1`.

## Build
`python tools/build.py [--deploy] [--ngx]` runs, and stops at the first failure:
1. `tools/build-device.py`: NVRTC compiles `pathtrace.cu` to OptiX IR and `nrc.cu`, `post.cu`, `offline.cu` to PTX
   (`--ptx`: `pathtrace.cu` as PTX under the same name, for A/B measurements).
2. `tools/build-native.ps1`: MinGW-w64 builds `spectralgi.dll` (many unused-parameter warnings are expected).
3. `tools/fetch-libs.py`: stages Embree / OIDN / oneTBB DLLs (only when missing).
4. `tools/build-ngxbridge.ps1`: the DLSS bridge with the portable MSVC (only with `--ngx` or when missing).
5. `tools/build-java.py`: javac against named Yarn, remap to intermediary, `build/libs/spectralgi-0.2.0.jar`;
   `--deploy` copies it into the instance's `mods` (a javac deprecation note on stderr is expected).

Always check exit codes: a failed native build once kept the previous DLL for several test rounds. The device files
are jar resources, so rebuild the jar after the device code before running Java tests (build.py does).

## Verify
- GPU regression suite, must print `PASS` (about 35 s):
  `java --enable-native-access=ALL-UNNAMED -cp build/libs/spectralgi-0.2.0.jar tools/OpticsCheck.java`
- Offline tests: run from a scratch directory (they write `./spectralgi/...`), system properties BEFORE the source
  file (after it they are program arguments and ignored), in PowerShell quote `-D` arguments with commas or dots:
  `java --enable-native-access=ALL-UNNAMED -cp <jar> '-Dms=8000' <repo>/tests/Review3Test.java`
  Review3Test (BDPT / VCM / MLT against PT), CheckpointTest, OfflineTest (`-DcpuTest=true` CPU against GPU), GiCheck,
  SplitTest, ReconTest, AdaptiveTest; see the test list in `docs/devlog.md`.
- In-game QA suite in the development instance (2560x1600 is the maintainer's display):
  `powershell -NoProfile -ExecutionPolicy Bypass -Command "& tools\instance\Launch.ps1 -Suite -Frames 240 -Width 2560 -Height 1600 -CaptureDir '<dir>' -JvmOption @('-Dspectralgi.qaWorldTime=3400')"`
  Always pass `-Dspectralgi.qaWorldTime=3400` there (the save's original time; other values are saved into the world).
  JVM options go through `-Command`, not `-File`. `summary.txt` reports `optix_p50_ms`, the internal size and exposure.
- Scripted shots in the throw-away QA game directory: `tools/qa/shots.ps1 -Runs <id> -Shots <list>` (never the real saves).
- QA hooks that open settings screens save their settings: back up and restore `config/spectralgi*.properties`.

## Rules that were learned the hard way
- Keep a single `optixTrace` call site per loop (walk, shadowRay); values kept alive across a trace are as expensive
  as extra call sites (7-30% measured).
- `trace()` is `optixTraverse` + reading the hit object (no closest-hit / miss program); the walk's own segment is
  followed by `optixReorder` (SER, `SPECTRALGI_SER=0` off). Reordering pays where the state across the trace is small:
  real-time walk (480 bytes) 1.7-2.5x, bidirectional walks 20-25%, the offline path tracer (2 kB) 1.4-2x SLOWER.
- `SPECTRALGI_OPTIX_LOG=4` prints `live state <program> N bytes` (state saved at every trace) and the compiler's
  register / spill statistics. Outputs carried to the end of a path cost state at every segment: write them to their
  buffers where they arise. Packing flags into one word gained nothing (the compiler already does).
- OptiX IR is not a drop-in for PTX: `offline.cu` as IR is 12x slower (register spills), and the real-time camera pass
  lost a `bool` member of a brace-initialised struct array (`Start`: sky light sampling silently off, no test failed).
  After changing how the device code is compiled, compare DLSS-path images and the adapted exposure against the old
  build (`tests/RtDlss.java -Dpng=`, `tests/ImageDiff.java`), not only OpticsCheck. 128 registers (the default) is the
  fastest limit for the real-time module (96, 160, 200, 255 measured).
- Per-pixel ratios are meaningless for noisy estimators: compare region totals (OpticsCheck does).
- OpticsCheck: variable names in `main()` must be unique (source-launch mode rejects redeclaration); rebuild the scene
  between `frames()` / `snapshots()` calls with a changed camera block (the temporal history is kept otherwise).
- Reference mode (flag 32) ignores the bounce cap: compare against real-time runs when testing truncation.
- Free flight in a medium samples scattering collisions only (absorption is analytic).
- Headless tools must not touch game classes: keep game-dependent code out of the SceneSnapshot / RenderQueue paths;
  JNI calls that touch CUDA go through `withOffline` (context and exceptions).
- No Fabric API: mod assets are not a resource pack, translations go through `Lang` (reads the jar's lang JSON).
- PowerShell 5.1 `Set-Content -Encoding utf8` writes a BOM that javac rejects: write files with `[IO.File]::WriteAllText`.
- The mod extracts its natives into `.spectralgi/native/<hash>/` under the working directory.
- Manifold sampling (MNEE) has an unexplained regional bias on one real scene: off for reference renders, never
  used by Adaptive.
- Exposure adaptation, DLSS history and the neural cache make consecutive real-time captures differ: compare
  repeated captures of one setting before reading a difference between settings.
- Film takes (`-Dspectralgi.film=`, `tools/film/shoot.py`) run server commands as an operator and move the player:
  only in a throw-away game directory. The director owns the game clock; settings a shot script changes (`set`)
  last until the next shot's set-up. Entity selectors do not find dead entities.
- Equal-time comparisons need the machine to themselves: check for other renders, encodes and games first (the
  maintainer may be playing), repeat a pair in the opposite order, and report every pair. Stop your own processes by
  PID after checking what they are, never by name: `java.exe` is also the maintainer's game. Games started by
  `Launch.ps1` show only `@...launch-N.args` on their command line.
- ffmpeg converts RGB to YUV with BT.601 by default: name the matrix (`scale=out_color_matrix=bt709`) whenever a
  result is tagged BT.709, as `tools/film/cut.py` does.
- Text patched into sources through a shell here-document can lose one level of backslashes (a backslash-n arrives
  as a line break inside a string literal): check the compiler output, or build the escape from `chr(92)`.
- Offline film shift (`OfflineParams.filmShift`, set by `NativeBridge.offlineFilm`): cinema frames for the Ray
  Reconstruction post-process (`-Dspectralgi.cinemaRr`, `tools/promo/RrDenoise.java`) move every pixel's filter centre
  by the frame's jitter. Any code that maps between film positions and pixels (camera rays, splats, reconnection) must
  go through `bidir::pixelSample` / `filteredSplat` / `reconFilm` or apply the shift itself; check with
  `Review3Test -DfilmShift=.3,-.2`.

## Repository
- `main` is pushed to `github.com/aidenljk/SpectralGI` (SHA-256 object format). The papers and their benchmark code
  live in `github.com/aidenljk/PRISM`.
- Third-party binaries (DLSS, OIDN, Embree, shader packs, Minecraft) are never committed.
- History before 2026-12-05 was reconstructed from folder backups; partial snapshots are marked in their messages.
